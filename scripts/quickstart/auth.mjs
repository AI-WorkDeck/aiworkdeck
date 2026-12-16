// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { randomBytes } from 'node:crypto'
import { mkdir, lstat, chmod, readFile, writeFile } from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

export const stateDir = process.env.AWD_QUICKSTART_STATE || fileURLToPath(new URL('../../.quickstart/', import.meta.url))
export async function protectDirectory(directory) {
  await mkdir(directory, { recursive: true, mode: 0o700 })
  const stat = await lstat(directory)
  if (!stat.isDirectory() || (process.getuid && stat.uid !== process.getuid())) throw new Error('Quickstart directory must belong to this user')
  await chmod(directory, 0o700)
}
export async function readProtected(file) {
  const stat = await lstat(file)
  if (!stat.isFile() || (process.getuid && (stat.uid !== process.getuid() || (stat.mode & 0o077)))) throw new Error('Quickstart credentials require an owned 0600 file')
  return JSON.parse(await readFile(file, 'utf8'))
}
export async function authenticate(base, directory = stateDir) {
  await protectDirectory(directory)
  const file = path.join(directory, 'account.json')
  let account
  try { account = await readProtected(file) } catch (error) {
    if (error.code !== 'ENOENT') throw error
    account = { username: `demo_${randomBytes(12).toString('hex')}`, password: randomBytes(32).toString('base64url'), displayName: 'Quickstart' }
    await writeFile(file, JSON.stringify(account), { flag: 'wx', mode: 0o600 })
  }
  // Registration is idempotent only for our randomly generated identity. Never change an existing password/data.
  async function call(route) {
    const response = await fetch(`${base}/api/auth/${route}`, { method: 'POST', redirect: 'error', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(account) })
    if (!response.ok) throw new Error(`Quickstart authentication returned HTTP ${response.status}`)
    return response.json()
  }
  let result = await call('login')
  if (result.code !== 0) result = await call('register')
  if (result.code !== 0 || !result.data?.sessionId || result.data.user?.username !== account.username) throw new Error('Quickstart account could not authenticate; existing credentials and data were preserved')
  const sessionFile = path.join(directory, 'session.json')
  // Reject symlinks/foreign files before replacing an earlier ordinary session.
  try { await readProtected(sessionFile) } catch (error) { if (error.code !== 'ENOENT') throw error }
  await writeFile(sessionFile, JSON.stringify(result.data), { mode: 0o600 })
  return result.data
}
export async function readSession() { return readProtected(path.join(stateDir, 'session.json')) }

// Docker and the backend receive the same random password through a protected env file.
if (process.argv[1] === fileURLToPath(import.meta.url) && process.argv.includes('--prepare-database')) {
  await protectDirectory(stateDir)
  for (const name of ['home', 'storage']) await protectDirectory(path.join(stateDir, name))
  // Supplying a private random admin password prevents DataInitializer's generated-password log.
  // It is not used for the demo login and never changes an existing database account.
  for (const [name, variable] of [['database.env', 'DB_PASSWORD'], ['admin.env', 'SECURITY_ADMIN_INITIAL_PASSWORD']]) {
    const file = path.join(stateDir, name)
    try {
      const stat = await lstat(file)
      if (!stat.isFile() || (process.getuid && (stat.uid !== process.getuid() || (stat.mode & 0o077)))) throw new Error('Unsafe credential file')
      if (!(new RegExp(`^${variable}=[a-f0-9]{64}\\n$`)).test(await readFile(file, 'utf8'))) throw new Error('Invalid credential file; preserved unchanged')
    } catch (error) {
      if (error.code !== 'ENOENT') throw error
      await writeFile(file, `${variable}=${randomBytes(32).toString('hex')}\n`, { flag: 'wx', mode: 0o600 })
    }
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url) && process.argv[2] === '--health') {
  const session = await readSession()
  const response = await fetch(`${process.argv[3]}/api/auth/me`, { redirect: 'error', headers: { 'X-Session-Id': session.sessionId } })
  const result = await response.json()
  if (!response.ok || result.code !== 0 || result.data?.id !== session.user.id) throw new Error('Authenticated quickstart health check failed')
}
