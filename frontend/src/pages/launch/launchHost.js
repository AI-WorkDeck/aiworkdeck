// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Which host the launch page runs in (dev-board#2055). A file:// page is only ever the desktop shell: if its
// preload bridge is late, wait for it; if it never comes, report a failed start instead of showing a lawyer the
// team-server sign-in page. Only a non-file page without the bridge is a browser on a team server.
// Zero-dependency so node --test can run it (tests/launch/launch-host.test.mjs).

/** @returns {Promise<'desktop'|'browser'|'bridge-missing'>} */
export async function resolveLaunchHost({ hasBridge, protocol, sleep, timeoutMs = 3000, stepMs = 100 }) {
  if (hasBridge()) return 'desktop'
  if (protocol !== 'file:') return 'browser'
  for (let waited = 0; waited < timeoutMs; waited += stepMs) {
    await sleep(stepMs)
    if (hasBridge()) return 'desktop'
  }
  return 'bridge-missing'
}
