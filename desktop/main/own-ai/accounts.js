// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// accounts.js — the user's own AI accounts (dev-board#2863).
//
// A key is kept encrypted in <dataDir>/credentials/ (encrypted-api-key-file-store.js), decrypted only here in the
// main process, and handed to the backend this shell started, over loopback with that child's control token. The
// backend keeps it in memory only, so it is handed over again after every backend start. The renderer can save or
// remove a key and see whether one is saved; it can never read one back.
//
// Shape follows Orca's src/main/deepseek/deepseek-credential-commands.ts (status / save / clear).
const path = require('path')
const { createEncryptedApiKeyFileStore } = require('./encrypted-api-key-file-store')
const { PLAN_REPORTED_CODES } = require('./plans-bridge')

// The four named providers have fixed addresses in the backend. Only `custom` carries its own, sealed together with
// its key so that nobody can redirect a saved key to another host without entering the key again.
const PROVIDERS = ['deepseek', 'claude', 'openai', 'openrouter', 'custom']
const LOOPBACK = ['127.0.0.1', 'localhost', '[::1]']
const ACCOUNTS_ROUTE = '/api/desktop/own-ai/accounts'
const LEGACY_ROUTE = '/api/desktop/own-ai/legacy-key'

function fail(code) {
  return Object.assign(new Error(`own AI account: ${code}`), { code })
}

function cleanKey(value) {
  const key = String(value ?? '').trim()
  // The key travels in an HTTP header: printable ASCII, one line.
  if (!key || key.length > 2048 || !/^[\x21-\x7e]+$/.test(key)) throw fail('invalid-key')
  return key
}

function cleanBaseUrl(value) {
  let url
  try { url = new URL(String(value ?? '').trim()) } catch (e) { throw fail('invalid-url') }
  const secure = url.protocol === 'https:' || (url.protocol === 'http:' && LOOPBACK.includes(url.hostname))
  if (!secure || url.username || url.password || url.search || url.hash) throw fail('invalid-url')
  return url.href.replace(/\/+$/, '')
}

function cleanAccount(provider, input) {
  if (provider !== 'custom') return { apiKey: cleanKey(input?.apiKey) }
  const baseUrl = cleanBaseUrl(input?.baseUrl)
  // A model service on this computer (Ollama and the like) usually has no key.
  const keyless = LOOPBACK.includes(new URL(baseUrl).hostname) && !String(input?.apiKey ?? '').trim()
  return { apiKey: keyless ? '' : cleanKey(input?.apiKey), baseUrl }
}

function isOpenRouter(baseUrl) {
  if (!baseUrl) return true
  try {
    const { protocol, hostname } = new URL(baseUrl)
    return protocol === 'https:' && hostname === 'openrouter.ai'
  } catch (e) { return false }
}

/**
 * @param {string} dir where the encrypted files live
 * @param {{isEncryptionAvailable(): boolean, encryptString(s: string): Buffer, decryptString(b: Buffer): string}} secretStore
 * @param {(method: string, route: string, body?: object) => Promise<{status: number, body: any}|null>} control
 *        request to the backend child this shell owns; null when it cannot be reached
 */
function createOwnAiAccounts({ dir, secretStore, control, retryDelayMs = 1000, plans = null }) {
  const stores = Object.fromEntries(PROVIDERS.map((provider) => [provider, createEncryptedApiKeyFileStore({
    path: path.join(dir, `own-ai-${provider}.enc`),
    envelopePrefix: `awd-own-ai-${provider}:v1:`,
    secretStore,
  })]))
  let details = {} // provider -> { baseUrl?, problem? } from the last read; never a key
  let legacy = 'none' // none | moved | kept
  let delivered = true // false while the backend has not received the current set
  let queue = Promise.resolve()
  const exclusive = (run) => {
    const next = queue.then(run, run)
    queue = next.catch(() => {})
    return next
  }
  const storeFor = (provider) => {
    if (!Object.prototype.hasOwnProperty.call(stores, provider)) throw fail('unknown-provider')
    return stores[provider]
  }

  async function readAccount(provider) {
    const secret = await stores[provider].read()
    return secret == null ? null : JSON.parse(secret)
  }

  /** Save, then read back: a key that cannot be opened again must not look saved. */
  async function writeAccount(provider, account) {
    await stores[provider].save(JSON.stringify(account))
    const back = await readAccount(provider)
    if (back?.apiKey !== account.apiKey || back?.baseUrl !== account.baseUrl) throw fail('write-failed')
  }

  /** Hand every readable account to the backend; the set replaces what it held before. */
  async function deliver() {
    const accounts = {}
    const seen = {}
    for (const provider of PROVIDERS) {
      try {
        // eslint-disable-next-line no-await-in-loop
        const account = await readAccount(provider)
        if (!account) continue
        accounts[provider] = account
        seen[provider] = account.baseUrl ? { baseUrl: account.baseUrl } : {}
      } catch (e) {
        seen[provider] = { problem: e.code || 'undecryptable' }
      }
    }
    details = seen
    delivered = false
    const response = await control('POST', ACCOUNTS_ROUTE, { accounts })
    delivered = response?.status === 204
    return delivered
  }

  /** The OpenRouter key older versions kept readable in the database: copy, verify, and only then clear it there. */
  async function migrateLegacyKey() {
    const response = await control('GET', LEGACY_ROUTE)
    if (response?.status !== 200 || !response.body?.apiKey) return
    legacy = 'kept'
    const { apiKey, baseUrl } = response.body
    const provider = isOpenRouter(baseUrl) ? 'openrouter' : 'custom'
    const account = cleanAccount(provider, { apiKey, baseUrl })
    const existing = await readAccount(provider)
    // A different key saved here since then stays, and so does the old one; the user decides.
    if (existing && (existing.apiKey !== account.apiKey || existing.baseUrl !== account.baseUrl)) return
    if (!existing) await writeAccount(provider, account)
    const cleared = await control('POST', `${LEGACY_ROUTE}/clear`, { apiKey })
    if (cleared?.status === 204) legacy = 'moved'
  }

  async function status() {
    const accounts = {}
    for (const provider of PROVIDERS) {
      // eslint-disable-next-line no-await-in-loop
      const saved = await stores[provider].has()
      accounts[provider] = { saved, ...(saved ? details[provider] : {}) }
    }
    if (!plans) return { accounts, legacy, delivered }
    const resolvedPlans = plans.snapshot() // never waits for a program: saving a key must not hang on one
    return {
      accounts,
      legacy,
      delivered: delivered && resolvedPlans.delivered !== false,
      plans: resolvedPlans.plans,
    }
  }

  function requirePlans() {
    if (!plans) throw fail('unknown-provider')
    return plans
  }

  return {
    /** Also hands over a set the backend missed, so a replaced or removed key does not stay in use there. */
    status: async () => {
      if (plans) await plans.status()
      return exclusive(async () => {
        if (!delivered) await deliver()
        return status()
      })
    },
    save: (provider, input) => exclusive(async () => {
      storeFor(provider)
      const account = cleanAccount(provider, input)
      // Adding /v1 to a saved local address is still the same service: a key left blank stays the saved one.
      if (provider === 'custom' && !account.apiKey) {
        const before = await readAccount(provider).catch(() => null)
        if (before?.baseUrl && account.baseUrl === `${before.baseUrl}/v1`) account.apiKey = before.apiKey
      }
      await writeAccount(provider, account)
      await deliver()
      return status()
    }),
    clear: (provider) => exclusive(async () => {
      await storeFor(provider).clear()
      await deliver()
      return status()
    }),
    planSignIn: async (provider, add) => {
      await requirePlans().planSignIn(provider, add === true)
      return exclusive(status)
    },
    planSwitchProfile: async (provider, id) => {
      await requirePlans().planSwitchProfile(provider, id)
      return exclusive(status)
    },
    planCancelSignIn: async (provider) => {
      await requirePlans().planCancelSignIn(provider)
      return exclusive(status)
    },
    planSignOut: async (provider) => {
      await requirePlans().planSignOut(provider)
      return exclusive(status)
    },
    planRecheck: async (provider) => {
      await requirePlans().planRecheck(provider)
      return exclusive(status)
    },
    planUsage: () => requirePlans().planUsage(),
    /** Call for every backend child that becomes fully ready: it starts with no keys or plan paths. */
    backendReady: async () => {
      const [accountsOk, plansOk] = await Promise.all([
        exclusive(async () => {
          try { await migrateLegacyKey() } catch (e) { /* the old key stays where it was; status says 'kept' */ }
          for (let attempt = 0; attempt < 3; attempt++) {
            // eslint-disable-next-line no-await-in-loop
            if (await deliver()) return true
            // eslint-disable-next-line no-await-in-loop
            await new Promise((resolve) => setTimeout(resolve, retryDelayMs))
          }
          return false
        }),
        plans ? plans.backendReady() : true,
      ])
      return accountsOk && plansOk
    },
    dispose: async () => {
      if (plans) await plans.dispose()
    },
  }
}

const REPORTED = [
  'invalid-key', 'invalid-url', 'unknown-provider', 'encryption-unavailable', 'undecryptable', 'unreadable',
  ...PLAN_REPORTED_CODES,
]

/** IPC: only the main window, only codes back (the renderer owns the wording in 20 languages). */
function registerOwnAiIpc(ipcMain, getAccounts, isMainWindow) {
  const handle = (channel, run) => ipcMain.handle(channel, async (event, payload) => {
    if (!isMainWindow(event)) return { ok: false, code: 'denied' }
    try {
      return { ok: true, ...await run(payload || {}) }
    } catch (e) {
      return { ok: false, code: REPORTED.includes(e?.code) ? e.code : 'write-failed' }
    }
  })
  handle('checkba:own-ai-status', () => getAccounts().status())
  handle('checkba:own-ai-save', ({ provider, apiKey, baseUrl }) => getAccounts().save(provider, { apiKey, baseUrl }))
  handle('checkba:own-ai-clear', ({ provider }) => getAccounts().clear(provider))
  handle('checkba:own-ai-plan-sign-in', ({ provider, add }) => getAccounts().planSignIn(provider, add))
  handle('checkba:own-ai-plan-cancel-sign-in', ({ provider }) => getAccounts().planCancelSignIn(provider))
  handle('checkba:own-ai-plan-switch-profile', ({ provider, id }) => getAccounts().planSwitchProfile(provider, id))
  handle('checkba:own-ai-plan-sign-out', ({ provider }) => getAccounts().planSignOut(provider))
  handle('checkba:own-ai-plan-recheck', ({ provider }) => getAccounts().planRecheck(provider))
  handle('checkba:own-ai-plan-usage', () => getAccounts().planUsage())
}

/** Electron safeStorage, minus the Linux fallback that only obfuscates with a fixed password. */
function systemSecretStore() {
  const { safeStorage } = require('electron')
  return {
    isEncryptionAvailable: () => safeStorage.isEncryptionAvailable() &&
      (process.platform !== 'linux' || safeStorage.getSelectedStorageBackend() !== 'basic_text'),
    encryptString: (text) => safeStorage.encryptString(text),
    decryptString: (data) => safeStorage.decryptString(data),
  }
}

module.exports = { PROVIDERS, createOwnAiAccounts, registerOwnAiIpc, systemSecretStore }
