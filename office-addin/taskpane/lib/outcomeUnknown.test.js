// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * dev-board#2279 (#471 follow-up):
 * Office (Word / Excel / PowerPoint) and WPS taskpanes share handleLocalAction + postOfficeResult
 * + ChatView tool chips. When an edit throws with partialResult.outcomeUnknown=true, or when the
 * backend already timed out waiting for the command receipt (received=false / postOfficeResult fails
 * after the host ran), the chip must land in the third state ('unknown', asking the user to verify
 * the document) rather than 'failed' or silent 'done'.
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const chatSessionSrc = readFileSync(new URL('./chatSession.js', import.meta.url), 'utf8')
const apiSrc = readFileSync(new URL('./api.js', import.meta.url), 'utf8')
const chatViewSrc = readFileSync(new URL('../components/ChatView.vue', import.meta.url), 'utf8')
const zhLocale = readFileSync(new URL('../locales/zh-CN.js', import.meta.url), 'utf8')
const enLocale = readFileSync(new URL('../locales/en-US.js', import.meta.url), 'utf8')

test('postOfficeResult parses server receipt so expired/timed-out requests are observable', () => {
  const fnMatch = apiSrc.match(/export async function postOfficeResult[\s\S]*?\n\}/)
  assert.ok(fnMatch, 'postOfficeResult must exist in api.js')
  assert.match(fnMatch[0], /resp\.json\(\)/, 'postOfficeResult must return parsed JSON receipt')
})

test('handleLocalAction maps partialResult.outcomeUnknown and late/lost receipts to unknown state', () => {
  const fnMatch = chatSessionSrc.match(/async function handleLocalAction[\s\S]*?\n\}/)
  assert.ok(fnMatch, 'handleLocalAction must exist in chatSession.js')
  const body = fnMatch[0]
  assert.match(body, /partialResult\?\.outcomeUnknown/,
    'handleLocalAction must inspect result.partialResult?.outcomeUnknown')
  assert.match(body, /chip\.status\s*=\s*[\s\S]{0,120}'unknown'/,
    'handleLocalAction must set chip.status to unknown rather than failed')
  assert.match(body, /received\s*===\s*false/,
    'handleLocalAction must detect when backend already timed out (receipt.received === false)')
})

test('ChatView renders unknown chip state and detail message distinctly from failed', () => {
  assert.match(chatViewSrc, /tool\.status\s*===\s*'unknown'/, 'ChatView must render unknown chip status')
  assert.match(chatViewSrc, /toolUnknownSuffix/, 'ChatView must use localized toolUnknownSuffix')
  assert.match(chatViewSrc, /\.tool-chip\.unknown\b/, 'ChatView must style unknown chips distinctly')
  assert.match(zhLocale, /toolUnknownSuffix\s*:/, 'zh-CN locale must define toolUnknownSuffix')
  assert.match(enLocale, /toolUnknownSuffix\s*:/, 'en-US locale must define toolUnknownSuffix')
})

test('Word/Excel/PPT and WPS taskpanes all route local commands through the shared handleLocalAction', () => {
  const hostBridgeSrc = readFileSync(new URL('./hostBridge.js', import.meta.url), 'utf8')
  assert.match(hostBridgeSrc, /family === 'office' \? executeOfficeCommand : family === 'wps' \? executeWpsCommand/)
  assert.match(chatSessionSrc, /result = await executeCommand\(action\.command, args,/)
})

test('read-only commands with late receipt (received=false) do not ask user to verify document edits', () => {
  const fnMatch = chatSessionSrc.match(/async function handleLocalAction[\s\S]*?\n\}/)
  assert.ok(fnMatch, 'handleLocalAction must exist in chatSession.js')
  const body = fnMatch[0]
  assert.match(body, /isPureReadCommand|pureRead/,
    'handleLocalAction must distinguish pure read commands when receipt.received === false')
  assert.match(body, /if\s*\(\s*pureRead\s*\)\s*\{[\s\S]{0,160}chip\.status\s*=\s*'failed'/,
    'pure read commands with late receipt must land in failed rather than unknown (check document)')
})
