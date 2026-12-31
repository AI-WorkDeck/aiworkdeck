// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Round-2 Part B general app UI/UX polish regressions (dev-board#2549, #2524, #2550, #2520, #2551, #2552).
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { JSDOM } from 'jsdom'

const read = (rel) => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')

// ---- #1 (dev-board#2549): staged progress + elapsed timer (>2s) in ideOpen.js ----

test('#1 ideOpen: staged opening feedback updates after >2s, switches on entering, and stops cleanly', async () => {
  const { createOpeningFeedback } = await import('../../src/utils/openingFeedback.js')
  const ideOpenSrc = read('utils/ideOpen.js')
  assert.match(ideOpenSrc, /createOpeningFeedback/, 'ideOpen.js wires createOpeningFeedback')
  assert.match(ideOpenSrc, /feedback\.setPhase\('enter'\)/, 'ideOpen.js updates stage when entering workbench')
  const shown = []
  let hidden = 0
  const fb = createOpeningFeedback({
    showLoading: (title) => shown.push(title),
    hideLoading: () => { hidden++ },
    t: (k, p) => (p ? `${k}:${JSON.stringify(p)}` : k),
    slowThresholdMs: 30,
    tickMs: 15,
  })
  fb.start()
  assert.equal(shown[0], 'account.busyOpeningFolder')
  await new Promise((r) => setTimeout(r, 70))
  assert.ok(shown.some((s) => s.startsWith('account.busyOpeningFolderSlow:')), `expected slow progress update, got ${JSON.stringify(shown)}`)
  fb.setPhase('enter')
  assert.equal(shown.at(-1), 'account.busyEnteringWorkbench')
  const countBeforePause = shown.length
  fb.pause()
  assert.equal(hidden, 1)
  await new Promise((r) => setTimeout(r, 40))
  assert.equal(shown.length, countBeforePause, 'pause stops timer updates')
  fb.stop()
  assert.equal(hidden, 2)
})

// ---- #2 (dev-board#2524): inline review chip & ball never cover body prose or left ruler ----

test('#2 inline-review: chip anchors in right margin gutter (clear of prose) and default ball clears left ruler', async (t) => {
  const { attachInlineReview } = await import('../../src/composables/zetaOfficeInlineReview.js')
  const dom = new JSDOM('<canvas></canvas><input><div class="awd-wa-panel" hidden></div>', { pretendToBeVisual: true, url: 'https://guest.test/' })
  const doc = dom.window.document
  const canvas = doc.querySelector('canvas')
  const input = doc.querySelector('input')
  let receive
  const api = attachInlineReview({
    canvas,
    input,
    language: 'zh-CN',
    execute: async () => ({
      success: true, available: true, revision: 1, paragraphIndex: 0, text: '但合同未约定单台设备的计算方式',
      offset: 10, hasSelection: false, cursorRectRaw: { pos: { X: 2000, Y: 2000 }, zoom: 100, charHeightPt: 12 },
    }),
    transport: { subscribe(fn) { receive = fn; return () => {} }, send() {} },
  })
  t.after(() => { api.destroy(); dom.window.close() })
  receive({
    __lo: 'lo-relay', type: 'inline-review-state', session: 'doc-r2', layoutKey: 'awd_inline_review_r2_test',
    ai: true, hidden: false, writable: true, status: 'ready', deepStatus: 'idle', revision: 1,
    findings: [{ id: 'f1', paragraphIndex: 0, start: 0, end: 5, expectedParagraph: '但合同未约定单台设备的计算方式', title: 't', message: 'm' }],
  })
  // Click in middle of page prose (x=320, y=220 in 1024px viewport)
  canvas.dispatchEvent(new dom.window.MouseEvent('mouseup', { button: 0, clientX: 320, clientY: 220 }))
  await new Promise((r) => setTimeout(r, 230))
  const chip = doc.querySelector('.awd-ir-chip')
  assert.equal(chip.hidden, false)
  const chipLeft = parseFloat(chip.style.left)
  assert.ok(chipLeft >= 800, `chip must anchor in right margin gutter instead of over mid-page prose (got left=${chipLeft})`)
  // Default ball must clear the left vertical ruler (bottom-right placement, not left:18px)
  const styleText = doc.querySelector('style').textContent
  assert.doesNotMatch(styleText, /\.awd-ir-ball\{[^}]*left:18px/, 'default ball must not overlap left vertical ruler')
  assert.match(styleText, /\.awd-ir-ball\{[^}]*right:/, 'default ball anchors on right edge away from vertical ruler')
})

// ---- #3 (dev-board#2550): editor toolbar clean overflow & save-bar spacing ----

test('#3 editor toolbar & save bar: no double border sliver, compact dropdowns, breathing room above ruler', () => {
  const toolbar = read('components/EditorToolbar.vue')
  const editor = read('components/LibreOfficeEditor.vue')
  assert.match(toolbar, /\.etb-fade-r\s*\{[^}]*right:\s*22px/, 'right fade sits outside the scroll arrow button instead of underneath it')
  assert.doesNotMatch(toolbar, /\.etb-page-r\s*\{[^}]*border-left:\s*1px/, 'right scroll button must not draw a colliding second border next to .etb-right')
  assert.match(toolbar, /is-compact/, 'toolbar applies compact styling at standard 3-pane widths')
  const saveBar = /\n\.libre-save-bar\s*\{([^}]*)\}/.exec(editor)
  assert.ok(saveBar, '.libre-save-bar CSS rule exists')
  const h = /height:\s*(\d+)px/.exec(saveBar[1])
  assert.ok(h && Number(h[1]) >= 26, `.libre-save-bar height must be >= 26px to clear ruler border (got ${h && h[1]})`)
})

// ---- #4 (dev-board#2520): single stop button, no duplicate thinking, hide 0-count / empty follow-up, no 2-turn = artifact ----

test('#4 chat thinking UX: single stop button, conditional follow-up & 0-count bar, non-duplicate thinking, rail threshold, concise hint', async () => {
  const ci = read('components/ChatInterface.vue')
  const strip = read('components/AgentMessage/NowDoingStrip.vue')
  const rail = read('components/AgentMessage/ChatTurnRail.vue')
  const zhChat = (await import('../../src/locales/zh-CN/chat.js')).default

  assert.equal((ci.match(/class="pause-btn"/g) || []).length, 0, 'no duplicate-looking pause button next to stop button')
  assert.equal((ci.match(/class="stop-btn"/g) || []).length, 2, 'exactly one stop button in empty and regular composers')
  assert.match(ci, /v-if="isStreaming && inputPrompt\.trim\(\)[^">]*"[^>]*class="follow-mode"/, 'follow-up mode toggle hidden until user composes')
  assert.match(ci, /v-if="isStreaming && inputPrompt\.trim\(\)[^">]*"[^>]*class="alternate-send"/, 'alternate send hidden until user composes')
  assert.match(ci, /v-if="modifiedFiles\.length > 0 \|\| createdFiles\.length > 0 \|\| legacyFileChanges\.length > 0 \|\| \(tokenUsage && tokenUsage\.totalTokens > 0\)"[^>]*class="status-bar-row"/, 'hide empty 0-count status bar')
  assert.match(ci, /v-if="modifiedFiles\.length > 0"[^>]*class="status-btn-wrapper"/, 'hide 0 modified count')
  assert.match(ci, /v-if="createdFiles\.length > 0"[^>]*class="status-btn-wrapper"/, 'hide 0 created count')
  assert.match(strip, /duplicateThinking/, 'NowDoingStrip suppresses duplicate thinking timer when ThinkingCard is already active')
  assert.match(rail, /v-if="turns\.length >= 4"/, 'ChatTurnRail only renders on longer multi-turn conversations (>= 4 turns), avoiding 2-turn = artifact')
  const renderedHint = zhChat.inputKeysHint.replace(/\{'@'\}/g, '@')
  assert.ok(renderedHint.length <= 34, `zh-CN inputKeysHint should stay concise without orphan wrap: ${renderedHint}`)
})

// ---- #5 (dev-board#2551): welcome page no slogan, non-truncating vault rail label, concise guide card ----

test('#5 welcome & rail: no workspace marketing slogans, concise vault railLabel, no orphan guide card char', async () => {
  const welcome = read('components/welcome/WelcomePane.vue')
  const zhVault = (await import('../../src/locales/zh-CN/vault.js')).default
  const zhWelcome = (await import('../../src/locales/zh-CN/welcome.js')).default

  assert.doesNotMatch(welcome, /onboarding\.unlock\.brand\.tagline/, 'functional welcome page must not render marketing tagline')
  assert.doesNotMatch(welcome, /onboarding\.unlock\.brand\.lead/, 'functional welcome page must not render marketing lead copy')
  assert.ok(zhVault.railLabel.length <= 4, `zh-CN vault.railLabel must fit rail without ellipsis (got "${zhVault.railLabel}")`)
  assert.ok(zhWelcome.guideStartDesc.length <= 20, `zh-CN guideStartDesc must fit cleanly in 2 lines without orphan char (got "${zhWelcome.guideStartDesc}")`)
})

// ---- #6 (dev-board#2552): no duplicate A avatar on solo project, wider top-bar title, live relative time, concise tag hint ----

test('#6 shell polish: solo local hides bottom-left member avatar, wider title max-width, live createdAt timer, concise tagEmptyHint', async () => {
  const po = read('pages/project-overview/project-overview.vue')
  const scss = read('pages/project-overview/project-overview.scss')
  const zhFiles = (await import('../../src/locales/zh-CN/files.js')).default

  assert.match(po, /class="rail-members-container"\s+v-if="hasNamedProject && !soloLocalProject && projectMembers && projectMembers\.length > 0"/,
    'solo local project hides duplicate bottom-left single-member avatar')
  const mediaRule = /@media\s*\(max-width:\s*1500px\)\s*\{([^}]*)\}/.exec(scss)
  assert.ok(mediaRule, '@media (max-width: 1500px) rule exists')
  assert.doesNotMatch(mediaRule[1], /max-width:\s*9em/, 'title must not be crushed to 9em at <=1500px')
  assert.match(po, /relativeTimeTick/, 'formatTime reacts to periodic relativeTimeTick so 刚刚 refreshes')
  const clearMatches = po.match(/clearInterval\(this\._relativeTimeTimer\)/g) || []
  assert.equal(clearMatches.length, 1, 'clearInterval(this._relativeTimeTimer) must appear only once (in beforeUnmount)')
  const beforeUnmountIdx = po.indexOf('beforeUnmount() {')
  assert.ok(beforeUnmountIdx >= 0, 'beforeUnmount() exists')
  const beforeUnmountBlock = po.slice(beforeUnmountIdx, beforeUnmountIdx + 1200)
  assert.match(beforeUnmountBlock, /clearInterval\(this\._relativeTimeTimer\)/,
    'beforeUnmount() tears down _relativeTimeTimer')
  const mergeWatcher = /'documentMergeState\.running'\(running\)\s*\{[\s\S]*?\n    \},/.exec(po)
  assert.ok(mergeWatcher, 'documentMergeState.running watcher exists')
  assert.doesNotMatch(mergeWatcher[0], /_relativeTimeTimer/,
    'documentMergeState.running watcher must not clear _relativeTimeTimer')
  assert.ok(zhFiles.tagEmptyHint.length <= 22, `zh-CN tagEmptyHint should fit cleanly without orphan char (got "${zhFiles.tagEmptyHint}")`)
})
