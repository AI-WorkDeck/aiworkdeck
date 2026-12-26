// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-FileCopyrightText: 2026 Lovecast Inc.
// SPDX-License-Identifier: AGPL-3.0-or-later AND MIT
/*
 * Ported from Orca (https://github.com/stablyai/orca), commit a976dd5a0f49b003dd15ee8c0f565bb45d609e12:
 *   src/main/credentials/encrypted-api-key-file-store.ts
 *   src/main/credentials/api-key-file-unreadable-error.ts
 *   src/shared/secure-storage/secure-file.ts (isUnreadableError)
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
const { readFile, rm } = require('node:fs/promises')
const { inCredentialFileOrder, credentialFileExists, hardenCredentialFile, stageCredentialFile } = require('./credential-file-io')

/** code: 'encryption-unavailable' | 'undecryptable' | 'unreadable'. Messages never contain the secret. */
class CredentialError extends Error {
  constructor(code) {
    super(`credential store: ${code}`)
    this.code = code
  }
}

const UNREADABLE = ['EPERM', 'EACCES', 'EBUSY', 'EMFILE', 'ENFILE', 'EIO']

/**
 * One secret in one file, `<prefix>encrypted:<base64>`. The key that opens it is held by the system
 * (macOS Keychain / Windows DPAPI) behind Electron safeStorage. There is no plaintext form: without
 * system encryption nothing is written.
 */
function createEncryptedApiKeyFileStore({ path, envelopePrefix, secretStore }) {
  const prefix = `${envelopePrefix}encrypted:`

  async function save(secret) {
    if (!secretStore.isEncryptionAvailable()) throw new CredentialError('encryption-unavailable')
    await stageCredentialFile(path, prefix + secretStore.encryptString(secret).toString('base64'))
  }

  async function read() {
    let text
    try {
      await hardenCredentialFile(path)
      text = await readFile(path, 'utf8')
    } catch (error) {
      if (error.code === 'ENOENT' || error.code === 'ENOTDIR') return null
      // Keep permission failures distinct from decryption failures: the saved key may still be valid.
      if (UNREADABLE.includes(error.code)) throw new CredentialError('unreadable')
      throw error
    }
    if (!text.startsWith(prefix)) throw new CredentialError('undecryptable')
    if (!secretStore.isEncryptionAvailable()) throw new CredentialError('encryption-unavailable')
    try {
      return secretStore.decryptString(Buffer.from(text.slice(prefix.length), 'base64'))
    } catch (error) {
      throw new CredentialError('undecryptable')
    }
  }

  return {
    has: () => inCredentialFileOrder(path, () => credentialFileExists(path)),
    save: (secret) => inCredentialFileOrder(path, () => save(secret)),
    read: () => inCredentialFileOrder(path, read),
    clear: () => inCredentialFileOrder(path, () => rm(path, { force: true })),
  }
}

module.exports = { createEncryptedApiKeyFileStore, CredentialError }
