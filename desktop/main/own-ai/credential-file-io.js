// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-FileCopyrightText: 2026 Lovecast Inc.
// SPDX-License-Identifier: AGPL-3.0-or-later AND MIT
/*
 * Ported from Orca (https://github.com/stablyai/orca), commit a976dd5a0f49b003dd15ee8c0f565bb45d609e12:
 *   src/main/credentials/credential-file-io.ts
 *   src/shared/file-write/windows-retry-file-operations.ts
 * Local changes are listed in the root UPSTREAM.md. The upstream notice follows.
 *
 * MIT License
 *
 * Copyright (c) 2026 Lovecast Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
const { randomBytes } = require('node:crypto')
const { chmod, mkdir, open, rename, rm, stat } = require('node:fs/promises')
const { dirname, resolve } = require('node:path')
const { setTimeout: delay } = require('node:timers/promises')

const operations = new Map()

/** Keep reads, replacements and deletes in invocation order, including failed operations. */
function inCredentialFileOrder(path, run) {
  const absolute = resolve(path)
  const key = process.platform === 'win32' ? absolute.toLowerCase() : absolute
  const next = (operations.get(key) ?? Promise.resolve()).then(run, run)
  const settled = next.catch(() => {})
  operations.set(key, settled)
  void settled.then(() => {
    if (operations.get(key) === settled) operations.delete(key)
  })
  return next
}

async function credentialFileExists(path) {
  try {
    await stat(path)
    return true
  } catch (error) {
    if (error.code === 'ENOENT' || error.code === 'ENOTDIR') return false
    return true // there, but not reachable right now: never report a saved key as absent
  }
}

async function hardenPosixPath(path, mode) {
  if (((await stat(path)).mode & 0o7777) !== mode) await chmod(path, mode)
}

/** On Windows the user profile ACL and DPAPI protect the file; there are no POSIX modes to set. */
async function hardenCredentialFile(path) {
  if (process.platform === 'win32') return
  try {
    await hardenPosixPath(dirname(path), 0o700)
    await hardenPosixPath(path, 0o600)
  } catch (error) {
    if (!['ENOENT', 'EPERM', 'EACCES', 'EROFS'].includes(error.code)) throw error
  }
}

// Windows AV handles transiently cause EPERM/EACCES/EBUSY during replacement; bound the retries (~750ms).
async function renameWithWindowsRetry(source, target) {
  for (let attempt = 1; ; attempt++) {
    try {
      await rename(source, target)
      return
    } catch (error) {
      if (process.platform !== 'win32' || attempt >= 6 || !['EPERM', 'EACCES', 'EBUSY'].includes(error.code)) throw error
      await delay(attempt * 50)
    }
  }
}

async function bestEffortFsyncDirectory(dir) {
  if (process.platform === 'win32') return
  try {
    const handle = await open(dir, 'r')
    try { await handle.sync() } finally { await handle.close() }
  } catch (error) { /* some filesystems reject directory fsync */ }
}

/** Atomic, durable replacement: exclusive temp file in the same directory, fsync, rename, fsync the directory. */
async function stageCredentialFile(path, data) {
  const dir = dirname(path)
  await mkdir(dir, { recursive: true, mode: 0o700 })
  if (process.platform !== 'win32') await hardenPosixPath(dir, 0o700)
  const temp = `${path}.${process.pid}.${randomBytes(8).toString('hex')}.tmp`
  try {
    const handle = await open(temp, 'wx', 0o600)
    try {
      await handle.writeFile(data)
      await handle.sync()
    } finally {
      await handle.close()
    }
    await renameWithWindowsRetry(temp, path)
    await bestEffortFsyncDirectory(dir)
  } finally {
    await rm(temp, { force: true })
  }
}

module.exports = { inCredentialFileOrder, credentialFileExists, hardenCredentialFile, stageCredentialFile }
