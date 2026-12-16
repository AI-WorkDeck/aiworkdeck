// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Source-Electron harnesses let the real shell own its backend. The driver may read
// its main-process credential from an owned file outside all screenshot/log artifacts.
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-test-credential-'))
fs.chmodSync(directory, 0o700)
const file = path.join(directory, 'launch')
process.once('exit', () => fs.rmSync(directory, { recursive: true, force: true }))
export function tokenPublication(root, snapshot = null) {
  const snapshotCode = snapshot ? `const backendHarness = require(${JSON.stringify(path.join(root, 'desktop/main/services/backend-service.js'))}); const originalFactory = backendHarness.createBackendDescriptor; backendHarness.createBackendDescriptor = () => { const descriptor = originalFactory(); const commands = descriptor.commands; descriptor.commands = ctx => commands(ctx).map(spec => ({...spec, args: spec.args.map(arg => arg === require('path').join(ctx.projectRoot, 'backend/target/backend-0.0.1-SNAPSHOT.jar') ? ${JSON.stringify(snapshot)} : arg)})); return descriptor; };` : '';
  return snapshotCode + `require('fs').writeFileSync(${JSON.stringify(file)}, require(${JSON.stringify(path.join(root, 'desktop/main/services/backend-access-token.js'))}).LAUNCH_TOKEN, { mode: 0o600 });`
}
export function ownedFetch(base) {
  const origin = new URL(base).origin
  return (input, init = {}) => {
    const url = typeof input === 'string' || input instanceof URL ? input : input.url
    if (new URL(url).origin !== origin || !fs.existsSync(file)) return globalThis.fetch(input, init)
    const headers = new Headers(init.headers || input.headers)
    headers.set('X-AWD-Local-Token', fs.readFileSync(file, 'utf8'))
    return globalThis.fetch(input, { ...init, headers, redirect: 'error' })
  }
}
