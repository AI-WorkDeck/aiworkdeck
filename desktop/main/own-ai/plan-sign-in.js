// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-FileCopyrightText: 2026 Lovecast Inc.
// SPDX-License-Identifier: AGPL-3.0-or-later AND MIT
/*
 * Ported from Orca (https://github.com/stablyai/orca), commit a976dd5a0f49b003dd15ee8c0f565bb45d609e12:
 *   src/main/codex-accounts/login/codex-login-session.ts
 *   src/main/codex-accounts/login/codex-copy-login.ts
 *   src/main/codex-accounts/login/codex-login-auth-url.ts
 *   src/main/codex/app-server/codex-app-server-handshake.ts
 *   src/main/codex/app-server/codex-app-server-session.ts
 *   src/main/claude-accounts/sign-in/claude-login-session.ts
 *   src/main/claude-accounts/sign-in/claude-command-process.ts
 *   src/main/claude-accounts/sign-in/claude-login-process-termination.ts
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

// Official-CLI sign-in, cancel, sign-out and status checks for ChatGPT and Claude plans (dev-board#2863).
// Never reads auth.json / .credentials.json or touches ~/.codex / ~/.claude; always queries official CLIs
// inside isolated directories under <dataDir>/ai-plans/{codex,claude}.
const { planProfiles } = require('./plan-profiles')
const { spawn } = require('node:child_process')
const { brand, brandText } = require('../brand')
const {
  PLAN_PROVIDERS,
  PLAN_SPECS,
  buildCleanPlanEnv,
  buildPlanSpawnArgs,
  ensureIsolatedHome,
  getPlanHomeDir,
  isPlanProvider,
  isProcessGroupAlive,
  onProcessEnd,
  probePlanProgram,
  terminateProcessTree,
} = require('./plan-programs')

const CODEX_AUTH_HOST = 'auth.openai.com'
const CODEX_LOGIN_TIMEOUT_MS = 180_000
const CLAUDE_LOGIN_TIMEOUT_MS = 600_000
const STATUS_TIMEOUT_MS = 15_000
const LOGOUT_TIMEOUT_MS = 15_000
const CANCEL_RPC_TIMEOUT_MS = 2_000
const MAX_JSONL_LINE_BYTES = 1024 * 1024
const MAX_OUTPUT_CHARS = 32 * 1024
const CODEX_APP_SERVER_ARGS = Object.freeze(['-c', 'features.plugins=false', 'app-server'])
const NON_SUBSCRIPTION_CLAUDE_AUTH_RE = /api[_-]?key|^console$|^bedrock$|^vertex$|^foundry$|^none$/i

function fail(code) {
  return Object.assign(new Error(`own AI plan: ${code}`), { code })
}

/** Only open HTTPS URLs hosted directly on auth.openai.com without embedded credentials. */
function isAllowedCodexAuthUrl(raw) {
  if (typeof raw !== 'string' || !raw.trim()) return false
  let parsed
  try {
    parsed = new URL(raw)
  } catch {
    return false
  }
  return (
    parsed.protocol === 'https:' &&
    parsed.hostname === CODEX_AUTH_HOST &&
    !parsed.username &&
    !parsed.password
  )
}

/** Codex subscription check: only `account.type === 'chatgpt'` counts as signed in with a ChatGPT plan. */
function parseCodexAccountReply(reply) {
  if (!reply || typeof reply !== 'object') return { status: 'unknown', signedIn: false }
  const { account } = reply
  if (!account || typeof account !== 'object') return { status: 'signed_out', signedIn: false }
  if (account.type !== 'chatgpt') return { status: 'signed_out', signedIn: false }
  const email = typeof account.email === 'string' && account.email.trim() ? account.email.trim() : undefined
  const planName = typeof account.planType === 'string' && account.planType.trim() ? account.planType.trim() : undefined
  return { status: 'signed_in', signedIn: true, email, planName }
}

/**
 * Codex `account/rateLimits/read`: how much of each plan window is used. Percentages and reset times only.
 * Returns the windows that carry a number, or null when the program gave none.
 */
function parseCodexRateLimits(reply) {
  const limits = reply && typeof reply === 'object' ? reply.rateLimits : null
  if (!limits || typeof limits !== 'object') return null
  const number = (value) => (typeof value === 'number' && Number.isFinite(value) && value > 0 ? value : null)
  const windows = [limits.primary, limits.secondary]
    .filter((w) => w && typeof w.usedPercent === 'number' && Number.isFinite(w.usedPercent))
    .map((w) => ({
      usedPercent: Math.min(100, Math.max(0, w.usedPercent)),
      minutes: number(w.windowDurationMins),
      resetsAt: number(w.resetsAt) && w.resetsAt * 1000, // the program reports seconds
    }))
  return windows.length ? windows : null
}

/**
 * Claude subscription check: parses `claude auth status --json`.
 * Rejects API-key or third-party cloud (`apiProvider !== 'firstParty'`) auth so billing stays on subscription.
 * Exact subscription `authMethod` value will be tightened once confirmed by real sign-in before release.
 * Invalid / missing JSON returns `unknown`. An unverified login is withheld from the backend.
 */
function parseClaudeStatusOutput(stdout, _code) {
  const trimmed = String(stdout || '').trim()
  if (!trimmed) return { ok: false, status: 'unknown', signedIn: false }
  let parsed
  try {
    parsed = JSON.parse(trimmed)
  } catch {
    return { ok: false, status: 'unknown', signedIn: false }
  }
  if (!parsed || typeof parsed !== 'object' || typeof parsed.loggedIn !== 'boolean') {
    return { ok: false, status: 'unknown', signedIn: false }
  }
  if (!parsed.loggedIn) return { ok: true, status: 'signed_out', signedIn: false }

  const authMethod = typeof parsed.authMethod === 'string' ? parsed.authMethod.trim() : ''
  const apiProvider = typeof parsed.apiProvider === 'string' ? parsed.apiProvider.trim() : ''
  if (authMethod && NON_SUBSCRIPTION_CLAUDE_AUTH_RE.test(authMethod)) {
    return { ok: true, status: 'signed_out', signedIn: false }
  }
  if (apiProvider && apiProvider.toLowerCase() !== 'firstparty') {
    return { ok: true, status: 'signed_out', signedIn: false }
  }

  const email = typeof parsed.email === 'string' && parsed.email.trim() ? parsed.email.trim() : undefined
  const rawPlan = parsed.subscriptionType || parsed.planName || parsed.plan
  const planName = typeof rawPlan === 'string' && rawPlan.trim() ? rawPlan.trim() : undefined
  return { ok: true, status: 'signed_in', signedIn: true, email, planName }
}

function linkSignals(primary, secondary) {
  if (!primary) return secondary
  if (!secondary) return primary
  return AbortSignal.any([primary, secondary])
}

/**
 * Create the plan sign-in & status manager for `chatgpt-plan` and `claude-plan`.
 */
function createPlanSignInManager({
  dataDir,
  probeProgram = probePlanProgram,
  probeOptions = {},
  openExternal,
  appVersion = '0.0.0',
  codexTimeoutMs = CODEX_LOGIN_TIMEOUT_MS,
  claudeTimeoutMs = CLAUDE_LOGIN_TIMEOUT_MS,
  statusTimeoutMs = STATUS_TIMEOUT_MS,
  logoutTimeoutMs = LOGOUT_TIMEOUT_MS,
  spawnImpl = spawn,
  env = process.env,
  platform = process.platform,
  onStateChange = () => {},
} = {}) {
  const activeProcesses = new Set() // Set<{ child, pid, pgid }>
  const activeCancels = new Map() // provider -> async () => void
  const activeSignInPromises = new Map() // provider -> Promise<void>
  const busyOps = new Set() // provider currently running signOut/recheck
  const disposeController = new AbortController()
  let usageRead = null // { controller, promise } while the official program is asked about plan use
  let disposed = false

  const profiles = Object.fromEntries(PLAN_PROVIDERS.map(provider =>
    [provider, planProfiles(dataDir ? getPlanHomeDir(dataDir, provider, platform) : '')]))
  const states = Object.fromEntries(
    PLAN_PROVIDERS.map((provider) => [
      provider,
      {
        program: profiles[provider] ? 'not_installed' : 'broken',
        version: undefined,
        minVersion: PLAN_SPECS[provider].minVersion,
        foundPath: undefined,
        command: [],
        envPatch: {},
        isBatchWrapper: false,
        home: profiles[provider]?.current() || '',
        signedIn: false,
        authStatus: 'signed_out', // 'signed_in' | 'signed_out' | 'unknown'
        signingIn: false,
        email: undefined,
        planName: undefined,
        lastError: undefined,
        probed: false,
      },
    ])
  )

  function requireProvider(provider) {
    if (!isPlanProvider(provider)) throw fail('unknown-provider')
    if (!profiles[provider]) throw fail('broken')
    return states[provider]
  }

  function backendStateOf(state) {
    if (state.program !== 'ok') return state.program
    return state.signedIn && state.authStatus === 'signed_in' ? 'ok' : 'signed_out'
  }

  function backendSignatureOf(provider, state) {
    return JSON.stringify([
      state.program,
      state.version || '',
      state.command,
      state.envPatch || {},
      Boolean(state.isBatchWrapper),
      state.home,
      backendStateOf(state),
      profiles[provider]?.selectedId?.(),
      profiles[provider]?.generation(),
      profiles[provider]?.revision(undefined, backendStateOf(state)),
      state.otherProfiles,
    ])
  }

  // What the listener last heard about each provider, so a change found on the way (e.g. by a sign-in the user then
  // cancelled) is still reported by the next check.
  const notified = Object.fromEntries(PLAN_PROVIDERS.map((p) => [p, backendSignatureOf(p, states[p])]))

  async function notifyStateChange(provider, state, meta) {
    notified[provider] = backendSignatureOf(provider, state)
    try { return await onStateChange(provider, meta) } catch { /* the listener reports its own failures */ }
  }

  function uiSnapshotOf(state) {
    const out = {
      program: state.program,
      minVersion: state.minVersion,
      signedIn: state.signedIn,
      signingIn: state.signingIn,
    }
    if (state.version) out.version = state.version
    if (state.program === 'outdated' && state.foundPath) out.programPath = state.foundPath
    if (state.signedIn && state.email) out.email = state.email
    if (state.signedIn && state.planName) out.planName = state.planName
    if (state.lastError) out.lastError = state.lastError
    if (state.authStatus === 'unknown') out.authStatus = 'unknown'
    return out
  }

  function getPlansStatus() {
    return Object.fromEntries(PLAN_PROVIDERS.map((p) => {
      const snapshot = uiSnapshotOf(states[p])
      const accounts = profiles[p]?.list() || []
      if (accounts.length > 1) snapshot.profiles = accounts
      return [p, snapshot]
    }))
  }

  /** Payload for PUT /api/desktop/own-ai/plans. Never includes email, planName, or tokens. */
  function getBackendPayload() {
    const plans = {}
    const otherProfiles = {}
    for (const provider of PLAN_PROVIDERS) {
      const s = states[provider]
      const usable = s.program === 'ok'
      plans[provider] = {
        command: usable ? [...s.command] : [],
        env: usable ? { ...(s.envPatch || {}) } : {},
        batch: usable ? Boolean(s.isBatchWrapper) : false,
        home: s.home,
        version: s.version || '',
        state: backendStateOf(s),
      }
      const slots = profiles[provider]
      if (!slots?.unchanged()) {
        if (usable) plans[provider].state = 'signed_out'
        continue
      }
      plans[provider].profileId = slots.selectedId()
      const generation = slots.generation()
      if (generation) plans[provider].loginGeneration = generation
      const revision = slots.revision(undefined, plans[provider].state)
      if (generation && revision) {
        plans[provider].stateRevision = revision
      } else if (usable) {
        plans[provider].state = 'signed_out'
      }
      if (s.otherProfiles?.length) {
        otherProfiles[provider] = s.otherProfiles
          .filter(item => usable || item.state !== 'ok')
          .map(item => ({ ...plans[provider], ...item }))
      }
    }
    return Object.keys(otherProfiles).length ? { plans, otherProfiles } : { plans }
  }

  function buildProviderEnv(provider, state) {
    const baseEnv = typeof env === 'function' ? env() : env
    const isolatedOverride =
      provider === 'chatgpt-plan' ? { CODEX_HOME: state.home } : { CLAUDE_CONFIG_DIR: state.home }
    return buildCleanPlanEnv(baseEnv, { ...(state.envPatch || {}), ...isolatedOverride }, platform)
  }

  function trackProcessEntry(entry) {
    activeProcesses.add(entry)
    return () => {
      if (!entry.pgid || !isProcessGroupAlive(entry.pgid)) {
        activeProcesses.delete(entry)
      }
    }
  }

  function spawnTracked(spawnCmd, spawnArgs, spawnOpts) {
    const child = spawnImpl(spawnCmd, spawnArgs, spawnOpts)
    const entry = {
      child,
      pid: child.pid ?? null,
      pgid: platform !== 'win32' ? (child.pid ?? null) : null,
    }
    activeProcesses.add(entry)
    return entry
  }

  async function cleanupTracked(entry) {
    await terminateProcessTree(entry, platform, { spawnImpl })
    activeProcesses.delete(entry)
  }

  /** Run a short-lived or login-lived Codex app-server JSON-RPC session with clean process-group teardown. */
  async function runCodexRpcSession(state, { timeoutMs, signal, onNotification, onClose }, body) {
    const effectiveSignal = linkSignals(signal, disposeController.signal)
    if (disposed || effectiveSignal?.aborted) throw fail('cancelled')
    await ensureIsolatedHome(state.home, platform)
    if (disposed || effectiveSignal?.aborted) throw fail('cancelled')
    const { spawnCmd, spawnArgs } = buildPlanSpawnArgs(state, CODEX_APP_SERVER_ARGS)
    const childEnv = buildProviderEnv('chatgpt-plan', state)

    let entry
    try {
      entry = spawnTracked(spawnCmd, spawnArgs, {
        env: childEnv,
        cwd: state.home,
        stdio: ['pipe', 'pipe', 'pipe'],
        windowsHide: true,
        detached: platform !== 'win32',
      })
    } catch {
      throw fail('broken')
    }
    const { child } = entry
    child.stdout?.setEncoding('utf8')

    let nextId = 1
    let exited = false
    let spawnError = null
    let timedOut = false
    const pending = new Map()
    let lineBuf = ''

    const failPending = (err) => {
      for (const waiter of pending.values()) waiter.reject(err)
      pending.clear()
    }

    child.stdin?.on('error', () => failPending(fail('sign_in_failed')))
    child.on('error', () => {
      // Never propagate raw OS spawn error messages containing local paths.
      spawnError = fail('broken')
      exited = true
      failPending(spawnError)
      try { onClose?.() } catch { /* ignore */ }
    })
    onProcessEnd(child, () => {
      exited = true
      failPending(fail('sign_in_failed'))
      try { onClose?.() } catch { /* ignore */ }
    })

    const handleLine = (line) => {
      if (!line.trim()) return
      let msg
      try {
        msg = JSON.parse(line)
      } catch {
        return
      }
      if (!msg || typeof msg !== 'object' || Array.isArray(msg)) return
      if (typeof msg.id === 'number') {
        const waiter = pending.get(msg.id)
        if (waiter) {
          pending.delete(msg.id)
          waiter.resolve(msg)
        }
      } else if (typeof msg.method === 'string') {
        try {
          onNotification?.(msg.method, msg.params)
        } catch {
          // Notification handler must not crash stdout listener.
        }
      }
    }

    child.stdout?.on('data', (chunk) => {
      lineBuf += chunk
      let newlineIdx = lineBuf.indexOf('\n')
      while (newlineIdx !== -1) {
        const line = lineBuf.slice(0, newlineIdx)
        lineBuf = lineBuf.slice(newlineIdx + 1)
        handleLine(line)
        newlineIdx = lineBuf.indexOf('\n')
      }
      if (Buffer.byteLength(lineBuf, 'utf8') > MAX_JSONL_LINE_BYTES) {
        lineBuf = ''
        failPending(fail('sign_in_failed'))
      }
    })
    child.stderr?.resume()

    const sendLine = (payload) => {
      if (!child.stdin || child.stdin.destroyed) throw fail('sign_in_failed')
      child.stdin.write(`${JSON.stringify(payload)}\n`)
    }

    const notify = (method, params) => {
      try {
        sendLine(params === undefined ? { method } : { method, params })
      } catch {
        // Fire-and-forget notification.
      }
    }

    const request = (method, params = {}, reqOpts = {}) => {
      if (spawnError) return Promise.reject(spawnError)
      if (timedOut) return Promise.reject(fail('sign_in_timeout'))
      if (exited) return Promise.reject(fail('sign_in_failed'))
      const id = nextId++
      return new Promise((resolve, reject) => {
        let reqTimer = null
        const done = (fn, val) => {
          if (reqTimer) clearTimeout(reqTimer)
          fn(val)
        }
        pending.set(id, {
          resolve: (msg) => {
            if (msg.error) done(reject, fail('sign_in_failed'))
            else done(resolve, msg.result)
          },
          reject: (err) => done(reject, err),
        })
        if (typeof reqOpts.timeoutMs === 'number') {
          reqTimer = setTimeout(() => {
            if (pending.delete(id)) reject(fail('sign_in_timeout'))
          }, reqOpts.timeoutMs)
        }
        try {
          sendLine({ id, method, params })
        } catch {
          pending.delete(id)
          done(reject, fail('sign_in_failed'))
        }
      })
    }

    let rejectSession
    const sessionAbortPromise = new Promise((_, reject) => {
      rejectSession = reject
    })

    const deadlineTimer =
      typeof timeoutMs === 'number'
        ? setTimeout(() => {
            timedOut = true
            failPending(fail('sign_in_timeout'))
            rejectSession(fail('sign_in_timeout'))
          }, timeoutMs)
        : null

    const onAbort = () => {
      failPending(fail('cancelled'))
      rejectSession(fail('cancelled'))
    }
    effectiveSignal?.addEventListener('abort', onAbort, { once: true })

    try {
      const work = (async () => {
        await request('initialize', {
          clientInfo: { name: brand.name.ascii.toLowerCase(), title: brandText('[[brand]]'), version: appVersion },
          capabilities: { experimentalApi: true },
        })
        notify('initialized')
        return await body({ request, notify })
      })()
      return await Promise.race([work, sessionAbortPromise])
    } finally {
      if (deadlineTimer) clearTimeout(deadlineTimer)
      effectiveSignal?.removeEventListener('abort', onAbort)
      try { child.stdin?.end() } catch { /* ignore */ }
      try { child.stdout?.destroy() } catch { /* ignore */ }
      try { child.stderr?.destroy() } catch { /* ignore */ }
      await cleanupTracked(entry)
    }
  }

  /** Run a Claude CLI command (`auth status --json`, `auth login --claudeai`, `auth logout`). */
  async function runClaudeProcess(state, args, { timeoutMs, signal, keepStdinOpen = false } = {}) {
    const effectiveSignal = linkSignals(signal, disposeController.signal)
    if (disposed || effectiveSignal?.aborted) throw fail('cancelled')
    await ensureIsolatedHome(state.home, platform)
    if (disposed || effectiveSignal?.aborted) throw fail('cancelled')
    const { spawnCmd, spawnArgs } = buildPlanSpawnArgs(state, args)
    const childEnv = buildProviderEnv('claude-plan', state)

    let entry
    try {
      entry = spawnTracked(spawnCmd, spawnArgs, {
        env: childEnv,
        cwd: state.home,
        stdio: [keepStdinOpen ? 'pipe' : 'ignore', 'pipe', 'pipe'],
        windowsHide: true,
        detached: platform !== 'win32',
      })
    } catch {
      throw fail('broken')
    }
    const { child } = entry
    child.stdout?.setEncoding('utf8')

    if (keepStdinOpen && child.stdin) {
      child.stdin.on('error', () => { /* ignore EPIPE during exit */ })
    }

    return new Promise((resolve, reject) => {
      let settled = false
      let stdout = ''
      let timedOut = false
      let cancelled = false

      const cleanupStreams = () => {
        clearTimeout(timer)
        effectiveSignal?.removeEventListener('abort', onAbort)
        if (keepStdinOpen) {
          try { child.stdin?.destroy() } catch { /* ignore */ }
        }
        try { child.stdout?.destroy() } catch { /* ignore */ }
        try { child.stderr?.destroy() } catch { /* ignore */ }
      }

      const finish = (fn, value) => {
        if (settled) return
        settled = true
        cleanupStreams()
        // Always clean up any grandchildren remaining in the process group even after leader exits.
        void cleanupTracked(entry).finally(() => fn(value))
      }

      const onAbort = () => {
        cancelled = true
        finish(reject, fail('cancelled'))
      }

      const timer = setTimeout(() => {
        timedOut = true
        finish(reject, fail('sign_in_timeout'))
      }, timeoutMs)

      child.stdout?.on('data', (chunk) => {
        if (stdout.length < MAX_OUTPUT_CHARS) stdout += chunk
      })
      child.stderr?.resume()

      child.on('error', () => {
        if (!cancelled && !timedOut) finish(reject, fail('broken'))
      })

      onProcessEnd(child, (code) => {
        if (cancelled || timedOut) return
        finish(resolve, { code, stdout })
      })

      if (effectiveSignal?.aborted) onAbort()
      else effectiveSignal?.addEventListener('abort', onAbort, { once: true })
    })
  }

  async function queryAuthStatus(provider, state, signal = null) {
    if (provider === 'chatgpt-plan') {
      try {
        const reply = await runCodexRpcSession(state, { timeoutMs: statusTimeoutMs, signal }, async (rpc) =>
          rpc.request('account/read', {}, { timeoutMs: statusTimeoutMs })
        )
        return parseCodexAccountReply(reply)
      } catch {
        return { status: 'unknown', signedIn: false }
      }
    }
    try {
      const { code, stdout } = await runClaudeProcess(state, ['auth', 'status', '--json'], {
        timeoutMs: statusTimeoutMs,
        signal,
        keepStdinOpen: false,
      })
      const parsed = parseClaudeStatusOutput(stdout, code)
      if (!parsed.ok) return { status: 'unknown', signedIn: false }
      return {
        status: parsed.status,
        signedIn: parsed.signedIn,
        email: parsed.email,
        planName: parsed.planName,
      }
    } catch {
      return { status: 'unknown', signedIn: false }
    }
  }

  /**
   * Plan use, asked from the official program. Claude has no such question, so only Codex answers.
   * Never changes what is known about the sign-in: no answer is just "no usage to show".
   */
  async function usage() {
    const state = states['chatgpt-plan']
    if (usageRead) return usageRead.promise
    if (disposed || backendStateOf(state) !== 'ok' || state.signingIn || busyOps.has('chatgpt-plan')) return {}
    const controller = new AbortController()
    const read = { controller }
    read.promise = runCodexRpcSession(state, { timeoutMs: statusTimeoutMs, signal: controller.signal }, async (rpc) =>
      rpc.request('account/rateLimits/read', {}, { timeoutMs: statusTimeoutMs })
    ).then(parseCodexRateLimits, () => null).then((windows) => {
      if (usageRead === read) usageRead = null
      return windows && !controller.signal.aborted ? { 'chatgpt-plan': windows } : {}
    })
    usageRead = read
    return read.promise
  }

  /** A sign-in, sign-out or check must not share the folder with a usage question that may refresh the login. */
  async function stopUsageRead(provider) {
    if (provider !== 'chatgpt-plan' || !usageRead) return
    usageRead.controller.abort()
    await usageRead.promise
  }

  function applyProgramResult(state, probe) {
    state.program = probe.program
    state.version = probe.version
    state.minVersion = probe.minVersion
    state.foundPath = probe.foundPath
    state.command = Array.isArray(probe.command) ? [...probe.command] : []
    state.envPatch = probe.envPatch ? { ...probe.envPatch } : {}
    state.isBatchWrapper = Boolean(probe.isBatchWrapper)
    if (!state.home && probe.home) state.home = probe.home
    state.probed = true
  }

  async function runProgramProbe(provider, signal = null) {
    return probeProgram(provider, {
      ...probeOptions,
      dataDir,
      // The version probe creates its working directory. Never recreate a missing bound home.
      profileHome: profiles[provider].hasIdentity() && !profiles[provider].available()
        ? states[provider].home + '.probe' : states[provider].home,
      env: typeof env === 'function' ? env() : env,
      platform,
      signal: linkSignals(signal, disposeController.signal),
      onTrackProcess: trackProcessEntry,
    })
  }

  function sameCommand(a, b) {
    return Array.isArray(a) && Array.isArray(b) && a.length === b.length && a.every((part, i) => part === b[i])
  }

  function blockIdentity(state) {
    state.authStatus = 'signed_out'
    state.signedIn = false
    state.email = undefined
    state.planName = undefined
    state.lastError = 'signed_out'
  }

  // Query the official status command separately for every indexed directory.
  // A missing directory must not be recreated by launching a CLI in it.
  async function checkProfiles(provider, state, target, skipSelected = false) {
    let requested
    const slots = profiles[provider]
    slots.clearVerified()
    for (const { id, selected } of slots.list()) {
      if (selected && skipSelected) continue
      const home = selected ? state.home : slots.other(id)
      const auth = slots.available(id) ? await queryAuthStatus(provider, { ...state, home }) : null
      if (disposed) return
      const matches = slots.verify(id, auth?.signedIn && auth.email)
      if (matches && id === target) requested = auth
      if (!selected) continue
      if (auth?.status === 'unknown') {
        state.authStatus = 'unknown'
        state.lastError = 'status_check_failed'
      } else if (!matches) {
        blockIdentity(state)
        if (auth?.status === 'signed_out') state.lastError = undefined
      } else {
        Object.assign(state, { signedIn: true, authStatus: 'signed_in',
          email: auth.email, planName: auth.planName, lastError: undefined })
      }
    }
    state.otherProfiles = slots.verifiedOthers()
    return requested
  }

  function pauseAll(provider, state) {
    const slots = profiles[provider]
    for (const { id } of slots.list()) {
      if (!slots.pause(id, backendStateOf(state)) && slots.generation(id)) state.lastError = 'status_check_failed'
    }
    state.otherProfiles = slots.verifiedOthers()
  }

  async function suspend(provider, state, signal) {
    blockIdentity(state)
    const slots = profiles[provider]
    const ticket = slots.beginSuspension(provider, backendStateOf(state))
    const receipt = await notifyStateChange(provider, state, { reason: 'suspend', ticket })
    if (signal?.aborted) throw fail('cancelled')
    if (disposed || !slots.acknowledgeSuspension(ticket, receipt)) throw fail('status_check_failed')
  }

  async function recheck(provider, { checkAuth = true } = {}) {
    const state = requireProvider(provider)
    if (state.signingIn || busyOps.has(provider)) throw fail('busy')
    busyOps.add(provider)
    try {
      await stopUsageRead(provider)
      const probe = await runProgramProbe(provider)
      const sameKnownOkTimedOut = Boolean(
        probe.timedOut
        && state.program === 'ok'
        && Array.isArray(state.command)
        && state.command.length > 0
        && probe.foundPath
        && state.foundPath
        && probe.foundPath === state.foundPath
        && (!probe.resolvedCommand || sameCommand(probe.resolvedCommand, state.command))
      )
      if (disposed) return getPlansStatus()
      if (sameKnownOkTimedOut) {
        if (!profiles[provider].pause()) blockIdentity(state)
        state.authStatus = 'unknown'
        state.lastError = 'status_check_failed'
        if (checkAuth && state.otherProfiles?.length) await checkProfiles(provider, state, undefined, true)
      } else {
        applyProgramResult(state, probe)
        if (state.program === 'ok' && checkAuth) {
          await checkProfiles(provider, state)
        } else if (state.program !== 'ok') {
          state.signedIn = false
          state.authStatus = 'signed_out'
          state.email = undefined
          state.planName = undefined
          state.lastError = undefined
          pauseAll(provider, state)
        } else {
          blockIdentity(state)
          if (!profiles[provider].pause()) state.lastError = 'status_check_failed'
        }
      }
    } catch {
      if (disposed) return getPlansStatus()
      blockIdentity(state)
      pauseAll(provider, state)
    } finally {
      busyOps.delete(provider)
    }
    if (backendSignatureOf(provider, state) !== notified[provider]) {
      await notifyStateChange(provider, state, { forceDeliver: false, reason: 'recheck' })
    }
    return getPlansStatus()
  }

  async function recheckAll({ checkAuth = true } = {}) {
    for (const provider of PLAN_PROVIDERS) {
      if (disposed || !profiles[provider] || states[provider].signingIn || busyOps.has(provider)) continue
      // eslint-disable-next-line no-await-in-loop
      await recheck(provider, { checkAuth })
    }
    return getPlansStatus()
  }

  /**
   * End a sign-in. `confirmed` means the official program itself said the sign-in worked, so its folder now holds the
   * new account: the backend must be told even if the status question afterwards failed or the user pressed cancel.
   */
  async function settleSignIn(provider, state, { confirmed, auth, cancelled, error }) {
    if (disposed) return
    const known = Boolean(auth) && auth.status !== 'unknown'
    if (confirmed) {
      state.signedIn = known && auth.signedIn
      state.authStatus = known ? auth.status : 'unknown'
      state.email = known && auth.signedIn ? auth.email : undefined
      state.planName = known && auth.signedIn ? auth.planName : undefined
      try {
        if (!state.signedIn || !profiles[provider].confirm(state.profileId, state.email)) {
          blockIdentity(state)
          if (!known) state.authStatus = 'unknown'
          state.lastError = known && !auth.signedIn ? 'sign_in_failed' : 'status_check_failed'
        } else state.lastError = undefined
      } catch {
        blockIdentity(state)
      }
    } else if (cancelled || error?.code === 'cancelled') {
      state.lastError = undefined
    } else {
      state.lastError = error?.code === 'sign_in_timeout' ? 'sign_in_timeout' : 'sign_in_failed'
    }
    activeCancels.delete(provider)
    state.signingIn = false
    if (state !== states[provider]) {
      // Adding a login must never change the account used by an existing conversation.
      const active = states[provider]
      active.lastError = state.lastError
      if (confirmed && state.signedIn) {
        await checkProfiles(provider, active)
        active.signingIn = false
        await notifyStateChange(provider, active, { forceDeliver: true, reason: 'profile_added' })
      } else {
        active.signingIn = false
      }
      return
    }
    if (confirmed) await notifyStateChange(provider, state, {
      forceDeliver: true, reason: state.signedIn ? 'sign_in' : 'recheck',
    })
  }

  async function runCodexSignInBackground(state, controller) {
    let loginId = null
    let cancelled = false
    let confirmed = false
    let auth = null
    let error = null
    let rpcRef = null

    let resolveCompletion
    const completionPromise = new Promise((resolve) => {
      resolveCompletion = resolve
    })

    activeCancels.set('chatgpt-plan', async () => {
      if (cancelled) return
      cancelled = true
      // While the app is closing there is no time to ask politely; ending the process ends the sign-in too.
      if (loginId && rpcRef && !confirmed && !disposed) {
        try {
          await rpcRef.request('account/login/cancel', { loginId }, { timeoutMs: CANCEL_RPC_TIMEOUT_MS })
        } catch {
          // Best-effort cancel before stopping the process.
        }
      }
      controller.abort()
      resolveCompletion({ cancelled: true })
    })

    try {
      await runCodexRpcSession(
        state,
        {
          timeoutMs: codexTimeoutMs,
          signal: controller.signal,
          onNotification: (method, params) => {
            if (method !== 'account/login/completed' || !loginId) return
            if (!params || typeof params !== 'object' || params.loginId !== loginId) return
            // INTERFACE-PLANS §2: ignore the trailing success:false sent after account/login/cancel.
            if (params.success === true) confirmed = true
            else if (cancelled) return
            resolveCompletion({ success: params.success === true })
          },
          onClose: () => {
            if (!cancelled) resolveCompletion({ exited: true })
          },
        },
        async (rpc) => {
          rpcRef = rpc
          const started = await rpc.request('account/login/start', { type: 'chatgpt' })
          loginId = typeof started?.loginId === 'string' && started.loginId ? started.loginId : null
          const authUrl = typeof started?.authUrl === 'string' ? started.authUrl : ''
          if (!loginId || !isAllowedCodexAuthUrl(authUrl)) {
            throw fail('sign_in_failed')
          }
          if (cancelled || controller.signal.aborted) {
            throw fail('cancelled')
          }
          if (typeof openExternal !== 'function') throw fail('sign_in_failed')
          await Promise.resolve(openExternal(authUrl))
          const outcome = await completionPromise
          if (!confirmed) throw fail(cancelled || outcome?.cancelled ? 'cancelled' : 'sign_in_failed')
          auth = parseCodexAccountReply(await rpc.request('account/read', {}, { timeoutMs: statusTimeoutMs }))
        }
      )
    } catch (err) {
      error = err
    } finally {
      rpcRef = null
      await settleSignIn('chatgpt-plan', state, { confirmed, auth, cancelled, error })
    }
  }

  async function runClaudeSignInBackground(state, controller) {
    let cancelled = false
    let confirmed = false
    let auth = null
    let error = null
    activeCancels.set('claude-plan', async () => {
      cancelled = true
      controller.abort()
    })

    try {
      const { code } = await runClaudeProcess(state, ['auth', 'login', '--claudeai'], {
        timeoutMs: claudeTimeoutMs,
        signal: controller.signal,
        keepStdinOpen: true,
      })
      if (code !== 0) throw fail('sign_in_failed')
      confirmed = true
      auth = await queryAuthStatus('claude-plan', state, controller.signal)
    } catch (err) {
      error = err
    } finally {
      await settleSignIn('claude-plan', state, { confirmed, auth, cancelled, error })
    }
  }

  /** Start sign-in asynchronously and return immediately so the UI can poll status() every second. */
  async function signIn(provider, { add = false } = {}) {
    const state = requireProvider(provider)
    if (disposed) throw fail('sign_in_failed')
    if (state.signingIn || busyOps.has(provider)) throw fail('busy')

    // Reserve the slot and register cancellation BEFORE probing so an early cancel stops everything.
    const controller = new AbortController()
    state.signingIn = true
    state.lastError = undefined
    activeCancels.set(provider, async () => {
      controller.abort()
    })

    try {
      await stopUsageRead(provider)
      if (!state.probed || state.program !== 'ok') {
        const probe = await runProgramProbe(provider, controller.signal)
        if (controller.signal.aborted || disposed) {
          state.signingIn = false
          activeCancels.delete(provider)
          return getPlansStatus()
        }
        applyProgramResult(state, probe)
      }
      if (controller.signal.aborted || disposed) {
        state.signingIn = false
        activeCancels.delete(provider)
        return getPlansStatus()
      }
      if (state.program !== 'ok') {
        state.signingIn = false
        activeCancels.delete(provider)
        throw fail(state.program)
      }
      if (!add && !profiles[provider].canLogin()) throw fail('status_check_failed')
      if (!add && profiles[provider].hasIdentity()) {
        // Withdraw the old route before the CLI can change its login in place.
        await suspend(provider, state, controller.signal)
      }
    } catch (err) {
      state.signingIn = false
      activeCancels.delete(provider)
      if (err?.code === 'cancelled' || controller.signal.aborted || disposed) {
        return getPlansStatus()
      }
      throw err
    }

    if (controller.signal.aborted || disposed) {
      state.signingIn = false
      activeCancels.delete(provider)
      return getPlansStatus()
    }
    const next = add ? profiles[provider].candidate() : null
    const target = next ? { ...state, home: next.home, profileId: next.id, signedIn: false, email: undefined, planName: undefined } : state
    const runner =
      provider === 'chatgpt-plan'
        ? runCodexSignInBackground(target, controller)
        : runClaudeSignInBackground(target, controller)

    const tracked = runner.finally(() => {
      if (activeSignInPromises.get(provider) === tracked) {
        activeSignInPromises.delete(provider)
      }
    })
    activeSignInPromises.set(provider, tracked)
    return getPlansStatus()
  }

  async function switchProfile(provider, id) {
    const state = requireProvider(provider)
    const home = profiles[provider].other(id)
    if (!home || disposed || state.program !== 'ok') throw fail('status_check_failed')
    if (state.signingIn || busyOps.has(provider)) throw fail('busy')
    busyOps.add(provider)
    try {
      await stopUsageRead(provider)
      const auth = await checkProfiles(provider, state, id)
      if (disposed || !auth) {
        await notifyStateChange(provider, state, { forceDeliver: true, reason: 'recheck' })
        throw fail('status_check_failed')
      }
      profiles[provider].select(id)
      state.otherProfiles = profiles[provider].verifiedOthers()
      Object.assign(state, { home, signedIn: true, authStatus: auth.status,
        email: auth.email, planName: auth.planName, lastError: undefined })
      await notifyStateChange(provider, state, { forceDeliver: true, reason: 'profile_switch' })
    } finally {
      busyOps.delete(provider)
    }
  }

  async function cancelSignIn(provider) {
    requireProvider(provider)
    const cancel = activeCancels.get(provider)
    if (cancel) {
      await cancel()
    }
    const pending = activeSignInPromises.get(provider)
    if (pending) await pending.catch(() => {})
    return getPlansStatus()
  }

  async function signOut(provider) {
    const state = requireProvider(provider)
    if (state.signingIn || busyOps.has(provider)) throw fail('busy')
    busyOps.add(provider)
    try {
      await stopUsageRead(provider)
      if (!state.probed || !state.command.length) {
        const probe = await runProgramProbe(provider)
        applyProgramResult(state, probe)
      }
      if (state.program === 'not_installed') throw fail('not_installed')
      if (state.program === 'broken' || !state.command.length) throw fail('broken')

      if (profiles[provider].hasIdentity()) {
        await suspend(provider, state)
      }
      // Run official logout for both 'ok' and 'outdated' CLIs; never silently fake logout.
      if (provider === 'chatgpt-plan') {
        await runCodexRpcSession(state, { timeoutMs: logoutTimeoutMs }, async (rpc) => {
          await rpc.request('account/logout', {}, { timeoutMs: logoutTimeoutMs })
        })
      } else {
        const { code } = await runClaudeProcess(state, ['auth', 'logout'], {
          timeoutMs: logoutTimeoutMs,
          keepStdinOpen: false,
        })
        if (code !== 0) throw fail('sign_in_failed')
      }

      state.signedIn = false
      state.authStatus = 'signed_out'
      state.email = undefined
      state.planName = undefined
      state.lastError = undefined
    } finally {
      busyOps.delete(provider)
    }
    await notifyStateChange(provider, state, { forceDeliver: true, reason: 'sign_out' })
    return getPlansStatus()
  }

  async function waitForSignIn(provider) {
    requireProvider(provider)
    const pending = activeSignInPromises.get(provider)
    if (pending) await pending
    return getPlansStatus()
  }

  /** Terminate all processes and process groups spawned by this manager (including active --version probes). */
  async function dispose() {
    disposed = true
    disposeController.abort()
    await Promise.allSettled([...activeCancels.values()].map((cancel) => cancel()))
    await Promise.allSettled(
      [...activeProcesses].map((entry) => cleanupTracked(entry))
    )
    activeProcesses.clear()
    await Promise.allSettled([...activeSignInPromises.values()])
  }

  return {
    getPlansStatus,
    getBackendPayload,
    recheck,
    recheckAll,
    signIn,
    switchProfile,
    cancelSignIn,
    signOut,
    waitForSignIn,
    usage,
    dispose,
    activeProcessCount: () => activeProcesses.size,
  }
}

module.exports = {
  CODEX_AUTH_HOST,
  CODEX_LOGIN_TIMEOUT_MS,
  CLAUDE_LOGIN_TIMEOUT_MS,
  isAllowedCodexAuthUrl,
  parseCodexAccountReply,
  parseCodexRateLimits,
  parseClaudeStatusOutput,
  terminateProcessTree,
  createPlanSignInManager,
}
