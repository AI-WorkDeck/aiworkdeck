// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { resolve, dirname } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const HERE = dirname(fileURLToPath(import.meta.url))
const FRONTEND = resolve(HERE, '../..')

// Import pure helpers without triggering uni/api runtime by loading only the pure exports via source eval or direct import.
const serviceSrc = readFileSync(resolve(FRONTEND, 'src/services/mobileAssignmentInbox.js'), 'utf8')
const componentSrc = readFileSync(resolve(FRONTEND, 'src/components/mobile/MobileAssignmentInbox.vue'), 'utf8')
const pageSrc = readFileSync(resolve(FRONTEND, 'src/pages/mobile-inbox/mobile-inbox.vue'), 'utf8')

// Evaluate pure helper functions cleanly in isolation (same pattern as standalone frontend unit tests).
function loadPureHelpers() {
  const cleaned = serviceSrc
    .replace(/^import .*$/gm, '')
    .replace(/export const /g, 'const ')
    .replace(/export function /g, 'function ')
  const fn = new Function(`${cleaned}\nreturn { OFFLINE_STATUSES, isOfflineStatus, buildInboxQuery, applyOptimisticDecision, formatOfflineTimestamp };`)
  return fn()
}

const helpers = loadPureHelpers()

test('buildInboxQuery encodes matter, status, deviceId, and clamps limit', () => {
  assert.equal(helpers.buildInboxQuery({ projectId: 7, status: 'pending', deviceId: 'mac-1', limit: 25 }),
    '?projectId=7&status=pending&deviceId=mac-1&limit=25')
  assert.equal(helpers.buildInboxQuery({ status: 'handled', limit: 999 }), '?status=handled&limit=100')
  assert.equal(helpers.buildInboxQuery({ status: 'all', limit: 0 }), '?status=all&limit=1')
  assert.equal(helpers.buildInboxQuery({ projectId: '', status: 'pending' }), '?status=pending&limit=50')
})

test('isOfflineStatus recognizes all graceful desktop-offline statuses', () => {
  assert.equal(helpers.isOfflineStatus('OFFLINE'), true)
  assert.equal(helpers.isOfflineStatus('NO_DESKTOP'), true)
  assert.equal(helpers.isOfflineStatus('TIMEOUT'), true)
  assert.equal(helpers.isOfflineStatus('ONLINE'), false)
  assert.equal(helpers.isOfflineStatus(''), false)
})

test('applyOptimisticDecision decrements badge instantly, allows ignore undo, and enforces terminal ACCEPTED immutability', () => {
  const entries = [
    { id: 101, decision: 'PENDING', read: false },
    { id: 102, decision: 'ACCEPTED', read: true },
  ]

  // Ignore -> decrements pending count from 2 to 1
  const ignored = helpers.applyOptimisticDecision(entries, 101, 'IGNORED', 2)
  assert.equal(ignored.ok, true)
  assert.equal(entries[0].decision, 'IGNORED')
  assert.equal(entries[0].read, true)
  assert.equal(ignored.nextPendingCount, 1)

  // Undo ignore -> restores pending count from 1 to 2
  const undone = helpers.applyOptimisticDecision(entries, 101, 'PENDING', 1)
  assert.equal(undone.ok, true)
  assert.equal(entries[0].decision, 'PENDING')
  assert.equal(undone.nextPendingCount, 2)

  // Accept -> decrements pending count from 2 to 1
  const accepted = helpers.applyOptimisticDecision(entries, 101, 'ACCEPTED', 2)
  assert.equal(accepted.ok, true)
  assert.equal(entries[0].decision, 'ACCEPTED')
  assert.equal(accepted.nextPendingCount, 1)

  // Terminal ACCEPTED cannot be reversed to IGNORED or PENDING
  const blockedIgnore = helpers.applyOptimisticDecision(entries, 101, 'IGNORED', 1)
  assert.equal(blockedIgnore.ok, false)
  assert.equal(blockedIgnore.errorKey, 'mobileInbox.acceptedImmutable')
  assert.equal(entries[0].decision, 'ACCEPTED')

  const blockedUndo = helpers.applyOptimisticDecision(entries, 102, 'PENDING', 1)
  assert.equal(blockedUndo.ok, false)
  assert.equal(blockedUndo.errorKey, 'mobileInbox.acceptedImmutable')
  assert.equal(entries[1].decision, 'ACCEPTED')
})

test('MobileAssignmentInbox meets Obsidian Pine, Duo layout, RTL, touch-target, and zero-bot copy rules', async () => {
  // Touch targets >= 44px (including expandable remarks link button, SF-1)
  assert.match(componentSrc, /min-height:\s*44px/)
  assert.match(componentSrc, /min-width:\s*44px/)
  const linkBtnBlock = componentSrc.slice(componentSrc.indexOf('.mbi-link-btn {'), componentSrc.indexOf('.mbi-link-btn::after'))
  assert.match(linkBtnBlock, /min-height:\s*44px/)
  assert.doesNotMatch(linkBtnBlock, /min-height:\s*36px/)
  // SF-4: splitFilenameSuffix + inset select chevron + RTL slide mirror
  assert.match(componentSrc, /splitFilenameSuffix/)
  assert.match(componentSrc, /\.mbi-draft-tail\s*\{[^}]*white-space:\s*nowrap/)
  assert.match(componentSrc, /unicode-bidi:\s*isolate/)
  assert.match(componentSrc, /\.mbi-matter-select\s*\{[^}]*appearance:\s*none/)
  assert.match(componentSrc, /\.mbi-matter-chevron\s*\{[^}]*inset-inline-end:\s*12px/)
  assert.match(componentSrc, /@keyframes\s+mbi-detail-enter-rtl/)
  // N-2: offline view hides filter bar and header badge is not duplicated in segment tab
  assert.match(componentSrc, /v-if="!isOffline"\s+class="mbi-filters"/)
  assert.doesNotMatch(componentSrc, /mbi-segment-count/)
  // iPhone Duo wide split layout
  assert.match(componentSrc, /@media\s*\(min-width:\s*720px\)/)
  // RTL logical CSS properties
  assert.match(componentSrc, /padding-inline:/)
  assert.match(componentSrc, /border-inline-start:/)
  assert.match(componentSrc, /text-align:\s*start/)
  // Tabular figures for numbers/costs/times
  assert.match(componentSrc, /font-variant-numeric:\s*tabular-nums/)
  // Safe area insets & reduced motion
  assert.match(componentSrc, /env\(safe-area-inset-bottom/)
  assert.match(componentSrc, /prefers-reduced-motion:\s*reduce/)
  // Uses host design tokens in CSS, no hardcoded hex colors
  const styleBlock = componentSrc.slice(componentSrc.indexOf('<style'))
  assert.match(styleBlock, /var\(--awd-accent\)/)
  assert.match(styleBlock, /var\(--awd-surface-2\)/)
  assert.doesNotMatch(styleBlock, /#[0-9a-fA-F]{3,6}\b/)
  // No undo button when entry.decision === 'ACCEPTED'
  const acceptedBlock = componentSrc.slice(componentSrc.indexOf("activeEntry.decision === 'ACCEPTED'"), componentSrc.indexOf("activeEntry.decision === 'IGNORED'"))
  assert.doesNotMatch(acceptedBlock, /undoIgnore/)
  // Page shell mounts component
  assert.match(pageSrc, /<MobileAssignmentInbox/)

  // Verify all 20 locales exist, load cleanly, and contain zero forbidden "bot" / 机器人 / 智能体 wording
  const localeDirs = readdirSync(resolve(FRONTEND, 'src/locales'), { withFileTypes: true })
    .filter(d => d.isDirectory())
    .map(d => d.name)
    .sort()
  assert.equal(localeDirs.length, 20, `expected 20 locales, found ${localeDirs.length}`)

  const forbidden = /\bbot\b|机器人|機器人|智能体|智能體/i
  for (const locale of localeDirs) {
    const file = resolve(FRONTEND, 'src/locales', locale, 'mobileInbox.js')
    const mod = await import(pathToFileURL(file).href)
    const dump = JSON.stringify(mod.default)
    assert.ok(mod.default && typeof mod.default.title === 'string' && mod.default.title.length > 0, `${locale} missing title`)
    assert.doesNotMatch(dump, forbidden, `${locale}/mobileInbox.js contains forbidden bot wording`)
  }
})

test('a decision that never reached the computer is rolled back and shown as offline, not as done', async () => {
  const from = componentSrc.indexOf('async submitDecision(')
  const method = componentSrc.slice(from, componentSrc.indexOf('chipOf(item)', from)).trim().replace(/,$/, '')
  const submit = reply => {
    const entry = { id: 101, decision: 'PENDING', read: false }
    const vm = { entries: [entry], pendingCount: 2, busy: false, actionError: '', _alive: true, deviceId: '', desktopOnline: true, desktopStatus: 'ONLINE', $t: k => k }
    const { submitDecision } = new Function('applyOptimisticDecision', 'decideMobileAssignmentEntry', 'errorText', `return { ${method} }`)(
      helpers.applyOptimisticDecision, async () => reply, () => 'error')
    return submitDecision.call(vm, entry, 'ACCEPTED').then(() => vm)
  }
  for (const desktopStatus of ['OFFLINE', 'NO_DESKTOP', 'TIMEOUT']) {
    const vm = await submit({ desktopOnline: false, desktopStatus, lastSeenAt: '2026-12-20T00:45:00Z', entry: null, pendingCount: null })
    assert.deepEqual([vm.entries[0].decision, vm.entries[0].read, vm.pendingCount, vm.desktopOnline, vm.desktopStatus, vm.busy],
      ['PENDING', false, 2, false, desktopStatus, false])
  }
  const saved = await submit({ desktopOnline: true, desktopStatus: 'ONLINE', entry: { id: 101, decision: 'ACCEPTED' }, pendingCount: 1 })
  assert.deepEqual([saved.entries[0].decision, saved.pendingCount, saved.desktopOnline], ['ACCEPTED', 1, true])
})
