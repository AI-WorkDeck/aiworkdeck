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
const { spawn } = require('node:child_process')
const fsp = require('node:fs/promises')
const path = require('node:path')
const {
  PLAN_PROVIDERS,
  PLAN_SPECS,
  buildCleanPlanEnv,
  buildPlanSpawnArgs,
  getPlanHomeDir,
  isPlanProvider,
  probePlanProgram,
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

/** Stop a spawned child and its process group (POSIX) or tree (Windows). */
async function terminateProcessTree(child, platform = process.platform, { spawnImpl = spawn, graceMs = 400 } = {}) {
  if (!child || child.exitCode !== null || child.signalCode !== null) return
  if (platform === 'win32') {
    if (child.pid) {
      await new Promise((resolve) => {
        try {
          const systemRoot = process.env.SystemRoot || process.env.WINDIR || 'C:\\Windows'
          const killer = spawnImpl(path.win32.join(systemRoot, 'System32', 'taskkill.exe'), [
            '/pid',
            String(child.pid),
            '/T',
            '/F',
          ], { stdio: 'ignore', windowsHide: true })
          killer.on('error', () => resolve())
          killer.on('close', () => resolve())
        } catch {
          resolve()
        }
      })
    }
    try { child.kill() } catch { /* already exited */ }
    return
  }

  const sendSignal = (sig) => {
    if (child.pid) {
      try {
        process.kill(-child.pid, sig)
        return
      } catch {
        // Process may not be a group leader; fall back to direct child.
      }
    }
    try { child.kill(sig) } catch { /* already exited */ }
  }

  sendSignal('SIGTERM')
  if (child.exitCode !== null || child.signalCode !== null) return
  await new Promise((resolve) => {
    let done = false
    const finish = () => {
      if (done) return
      done = true
      clearTimeout(timer)
      child.off('close', finish)
      child.off('exit', finish)
      resolve()
    }
    const timer = setTimeout(() => {
      sendSignal('SIGKILL')
      finish()
    }, graceMs)
    timer.unref?.()
    child.once('close', finish)
    child.once('exit', finish)
  })
}

async function ensureIsolatedHome(dir, platform = process.platform) {
  await fsp.mkdir(dir, { recursive: true, mode: 0o700 })
  if (platform !== 'win32') {
    await fsp.chmod(dir, 0o700).catch(() => {})
  }
}

function parseCodexAccountReply(reply) {
  const account = reply && typeof reply === 'object' ? reply.account : null
  if (!account || typeof account !== 'object') return { signedIn: false }
  if (account.type === 'apiKey') return { signedIn: false }
  const email = typeof account.email === 'string' && account.email.trim() ? account.email.trim() : undefined
  const planName = typeof account.planType === 'string' && account.planType.trim() ? account.planType.trim() : undefined
  return { signedIn: true, email, planName }
}

function parseClaudeStatusOutput(stdout, code) {
  const trimmed = String(stdout || '').trim()
  if (trimmed) {
    try {
      const parsed = JSON.parse(trimmed)
      if (parsed && typeof parsed === 'object' && typeof parsed.loggedIn === 'boolean') {
        if (!parsed.loggedIn) return { ok: true, signedIn: false }
        const email = typeof parsed.email === 'string' && parsed.email.trim() ? parsed.email.trim() : undefined
        const rawPlan = parsed.subscriptionType || parsed.planName || parsed.plan
        const planName = typeof rawPlan === 'string' && rawPlan.trim() ? rawPlan.trim() : undefined
        return { ok: true, signedIn: true, email, planName }
      }
    } catch {
      // Fall through to non-JSON handling below.
    }
  }
  // INTERFACE-PLANS §2: exit code 1 when not logged in is normal, not an error.
  if (code === 1) return { ok: true, signedIn: false }
  return { ok: false, signedIn: false }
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
  const activeChildren = new Set()
  const activeCancels = new Map() // provider -> async () => void
  const activeSignInPromises = new Map() // provider -> Promise<void>
  const busyOps = new Set() // provider currently running signOut/recheck
  let disposed = false

  const states = Object.fromEntries(
    PLAN_PROVIDERS.map((provider) => [
      provider,
      {
        program: 'not_installed',
        version: undefined,
        minVersion: PLAN_SPECS[provider].minVersion,
        command: [],
        envPatch: {},
        isBatchWrapper: false,
        home: dataDir ? getPlanHomeDir(dataDir, provider, platform) : '',
        signedIn: false,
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
    return states[provider]
  }

  function backendStateOf(state) {
    if (state.program !== 'ok') return state.program
    return state.signedIn ? 'ok' : 'signed_out'
  }

  function backendSignatureOf(state) {
    return JSON.stringify([state.program, state.version || '', state.command, state.home, state.signedIn])
  }

  function uiSnapshotOf(state) {
    const out = {
      program: state.program,
      minVersion: state.minVersion,
      signedIn: state.signedIn,
      signingIn: state.signingIn,
    }
    if (state.version) out.version = state.version
    if (state.signedIn && state.email) out.email = state.email
    if (state.signedIn && state.planName) out.planName = state.planName
    if (state.lastError) out.lastError = state.lastError
    return out
  }

  function getPlansStatus() {
    return Object.fromEntries(PLAN_PROVIDERS.map((p) => [p, uiSnapshotOf(states[p])]))
  }

  /** Payload for PUT /api/desktop/own-ai/plans. Never includes email, planName, or tokens. */
  function getBackendPayload() {
    const plans = {}
    for (const provider of PLAN_PROVIDERS) {
      const s = states[provider]
      plans[provider] = {
        command: s.program === 'ok' ? [...s.command] : [],
        home: s.home,
        version: s.version || '',
        state: backendStateOf(s),
      }
    }
    return { plans }
  }

  function buildProviderEnv(provider, state) {
    const baseEnv = typeof env === 'function' ? env() : env
    const isolatedOverride =
      provider === 'chatgpt-plan' ? { CODEX_HOME: state.home } : { CLAUDE_CONFIG_DIR: state.home }
    return buildCleanPlanEnv(baseEnv, { ...(state.envPatch || {}), ...isolatedOverride }, platform)
  }

  function trackChild(child) {
    activeChildren.add(child)
    const untrack = () => activeChildren.delete(child)
    child.once('exit', untrack)
    child.once('close', untrack)
    child.once('error', untrack)
    return child
  }

  /** Run a short-lived or login-lived Codex app-server JSON-RPC session with clean teardown. */
  async function runCodexRpcSession(state, { timeoutMs, signal, onNotification }, body) {
    if (disposed || signal?.aborted) throw fail('cancelled')
    await ensureIsolatedHome(state.home, platform)
    const { spawnCmd, spawnArgs } = buildPlanSpawnArgs(state, CODEX_APP_SERVER_ARGS)
    const childEnv = buildProviderEnv('chatgpt-plan', state)
    const child = trackChild(
      spawnImpl(spawnCmd, spawnArgs, {
        env: childEnv,
        stdio: ['pipe', 'pipe', 'pipe'],
        windowsHide: true,
        detached: platform !== 'win32',
      })
    )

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

    child.stdin?.on('error', (err) => failPending(err))
    child.on('error', (err) => {
      spawnError = err
      exited = true
      failPending(err)
    })
    child.on('close', () => {
      exited = true
      failPending(fail('sign_in_failed'))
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
          // Notification handler must not crash the stdout listener.
        }
      }
    }

    child.stdout?.on('data', (chunk) => {
      lineBuf += chunk.toString('utf8')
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
    // Drain stderr without logging or storing user-sensitive content.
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
        } catch (err) {
          pending.delete(id)
          done(reject, err)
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
    signal?.addEventListener('abort', onAbort, { once: true })

    try {
      const work = (async () => {
        await request('initialize', {
          clientInfo: { name: 'ai_workdeck_desktop', title: 'AI WorkDeck', version: appVersion },
          capabilities: { experimentalApi: true },
        })
        notify('initialized')
        return await body({ request, notify })
      })()
      return await Promise.race([work, sessionAbortPromise])
    } finally {
      if (deadlineTimer) clearTimeout(deadlineTimer)
      signal?.removeEventListener('abort', onAbort)
      try { child.stdin?.end() } catch { /* ignore */ }
      try { child.stdout?.destroy() } catch { /* ignore */ }
      try { child.stderr?.destroy() } catch { /* ignore */ }
      await terminateProcessTree(child, platform, { spawnImpl })
    }
  }

  /** Run a Claude CLI command (`auth status --json`, `auth login --claudeai`, `auth logout`). */
  async function runClaudeProcess(state, args, { timeoutMs, signal, keepStdinOpen = false } = {}) {
    if (disposed || signal?.aborted) throw fail('cancelled')
    await ensureIsolatedHome(state.home, platform)
    const { spawnCmd, spawnArgs } = buildPlanSpawnArgs(state, args)
    const childEnv = buildProviderEnv('claude-plan', state)
    const child = trackChild(
      spawnImpl(spawnCmd, spawnArgs, {
        env: childEnv,
        stdio: [keepStdinOpen ? 'pipe' : 'ignore', 'pipe', 'pipe'],
        windowsHide: true,
        detached: platform !== 'win32',
      })
    )

    if (keepStdinOpen && child.stdin) {
      child.stdin.on('error', () => { /* ignore EPIPE during exit */ })
    }

    return new Promise((resolve, reject) => {
      let settled = false
      let stdout = ''
      let timedOut = false
      let cancelled = false

      const cleanup = () => {
        clearTimeout(timer)
        signal?.removeEventListener('abort', onAbort)
        if (keepStdinOpen) {
          try { child.stdin?.destroy() } catch { /* ignore */ }
        }
      }

      const finish = (fn, value) => {
        if (settled) return
        settled = true
        cleanup()
        fn(value)
      }

      const stopAndFinish = (err) => {
        if (settled) return
        settled = true
        cleanup()
        void terminateProcessTree(child, platform, { spawnImpl }).finally(() => reject(err))
      }

      const onAbort = () => {
        cancelled = true
        stopAndFinish(fail('cancelled'))
      }

      const timer = setTimeout(() => {
        timedOut = true
        stopAndFinish(fail('sign_in_timeout'))
      }, timeoutMs)

      child.stdout?.on('data', (chunk) => {
        if (stdout.length < MAX_OUTPUT_CHARS) stdout += chunk.toString('utf8')
      })
      // Drain stderr without leaking raw text into logs or errors.
      child.stderr?.resume()

      child.on('error', () => {
        if (!cancelled && !timedOut) finish(reject, fail('sign_in_failed'))
      })

      child.on('close', (code) => {
        if (cancelled || timedOut) return
        finish(resolve, { code, stdout })
      })

      if (signal?.aborted) onAbort()
      else signal?.addEventListener('abort', onAbort, { once: true })
    })
  }

  async function queryAuthStatus(provider, state) {
    if (provider === 'chatgpt-plan') {
      try {
        const reply = await runCodexRpcSession(state, { timeoutMs: statusTimeoutMs }, async (rpc) =>
          rpc.request('account/read', {}, { timeoutMs: statusTimeoutMs })
        )
        return parseCodexAccountReply(reply)
      } catch {
        return { signedIn: false }
      }
    }
    try {
      const { code, stdout } = await runClaudeProcess(state, ['auth', 'status', '--json'], {
        timeoutMs: statusTimeoutMs,
        keepStdinOpen: false,
      })
      const parsed = parseClaudeStatusOutput(stdout, code)
      return parsed.ok
        ? { signedIn: parsed.signedIn, email: parsed.email, planName: parsed.planName }
        : { signedIn: false }
    } catch {
      return { signedIn: false }
    }
  }

  function applyProgramResult(state, probe) {
    state.program = probe.program
    state.version = probe.version
    state.minVersion = probe.minVersion
    state.command = Array.isArray(probe.command) ? [...probe.command] : []
    state.envPatch = probe.envPatch ? { ...probe.envPatch } : {}
    state.isBatchWrapper = Boolean(probe.isBatchWrapper)
    if (probe.home) state.home = probe.home
    state.probed = true
  }

  async function recheck(provider, { checkAuth = true } = {}) {
    const state = requireProvider(provider)
    if (state.signingIn || busyOps.has(provider)) throw fail('busy')
    busyOps.add(provider)
    const before = backendSignatureOf(state)
    try {
      const probe = await probeProgram(provider, {
        ...probeOptions,
        dataDir,
        env: typeof env === 'function' ? env() : env,
        platform,
      })
      applyProgramResult(state, probe)
      state.lastError = undefined
      if (state.program === 'ok' && checkAuth) {
        const auth = await queryAuthStatus(provider, state)
        state.signedIn = auth.signedIn
        state.email = auth.signedIn ? auth.email : undefined
        state.planName = auth.signedIn ? auth.planName : undefined
      } else if (state.program !== 'ok') {
        state.signedIn = false
        state.email = undefined
        state.planName = undefined
      }
    } finally {
      busyOps.delete(provider)
    }
    if (backendSignatureOf(state) !== before) {
      await Promise.resolve(onStateChange(provider)).catch(() => {})
    }
    return getPlansStatus()
  }

  async function recheckAll({ checkAuth = true } = {}) {
    for (const provider of PLAN_PROVIDERS) {
      if (states[provider].signingIn || busyOps.has(provider)) continue
      // eslint-disable-next-line no-await-in-loop
      await recheck(provider, { checkAuth })
    }
    return getPlansStatus()
  }

  async function runCodexSignInBackground(state, controller) {
    let loginId = null
    let cancelled = false
    let rpcRef = null

    let resolveCompletion
    const completionPromise = new Promise((resolve) => {
      resolveCompletion = resolve
    })

    activeCancels.set('chatgpt-plan', async () => {
      if (cancelled) return
      cancelled = true
      if (loginId && rpcRef) {
        try {
          await rpcRef.request('account/login/cancel', { loginId }, { timeoutMs: CANCEL_RPC_TIMEOUT_MS })
        } catch {
          // Best-effort cancel before stopping the process.
        }
      }
      controller.abort()
      resolveCompletion({ cancelled: true })
    })

    const before = backendSignatureOf(state)
    try {
      const auth = await runCodexRpcSession(
        state,
        {
          timeoutMs: codexTimeoutMs,
          signal: controller.signal,
          onNotification: (method, params) => {
            if (method !== 'account/login/completed' || !loginId) return
            if (!params || typeof params !== 'object' || params.loginId !== loginId) return
            // INTERFACE-PLANS §2: ignore the trailing success:false sent after account/login/cancel.
            if (cancelled) return
            resolveCompletion({ success: params.success === true })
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
          if (cancelled || outcome?.cancelled) throw fail('cancelled')
          if (!outcome?.success) throw fail('sign_in_failed')
          const readReply = await rpc.request('account/read', {}, { timeoutMs: statusTimeoutMs })
          const parsed = parseCodexAccountReply(readReply)
          if (!parsed.signedIn) throw fail('sign_in_failed')
          return parsed
        }
      )
      if (!cancelled) {
        state.signedIn = true
        state.email = auth.email
        state.planName = auth.planName
        state.lastError = undefined
      }
    } catch (err) {
      if (cancelled || err?.code === 'cancelled') {
        state.lastError = undefined
      } else if (err?.code === 'sign_in_timeout') {
        state.lastError = 'sign_in_timeout'
      } else {
        state.lastError = 'sign_in_failed'
      }
    } finally {
      rpcRef = null
      activeCancels.delete('chatgpt-plan')
      state.signingIn = false
      if (backendSignatureOf(state) !== before) {
        await Promise.resolve(onStateChange('chatgpt-plan')).catch(() => {})
      }
    }
  }

  async function runClaudeSignInBackground(state, controller) {
    let cancelled = false
    activeCancels.set('claude-plan', async () => {
      if (cancelled) return
      cancelled = true
      controller.abort()
    })

    const before = backendSignatureOf(state)
    try {
      const { code } = await runClaudeProcess(state, ['auth', 'login', '--claudeai'], {
        timeoutMs: claudeTimeoutMs,
        signal: controller.signal,
        keepStdinOpen: true,
      })
      if (cancelled || controller.signal.aborted) throw fail('cancelled')
      if (code !== 0) throw fail('sign_in_failed')
      const auth = await queryAuthStatus('claude-plan', state)
      if (cancelled || controller.signal.aborted) throw fail('cancelled')
      if (!auth.signedIn) throw fail('sign_in_failed')
      state.signedIn = true
      state.email = auth.email
      state.planName = auth.planName
      state.lastError = undefined
    } catch (err) {
      if (cancelled || err?.code === 'cancelled') {
        state.lastError = undefined
      } else if (err?.code === 'sign_in_timeout') {
        state.lastError = 'sign_in_timeout'
      } else {
        state.lastError = 'sign_in_failed'
      }
    } finally {
      activeCancels.delete('claude-plan')
      state.signingIn = false
      if (backendSignatureOf(state) !== before) {
        await Promise.resolve(onStateChange('claude-plan')).catch(() => {})
      }
    }
  }

  /** Start sign-in asynchronously and return immediately so the UI can poll status() every second. */
  async function signIn(provider) {
    const state = requireProvider(provider)
    if (disposed) throw fail('sign_in_failed')
    if (state.signingIn || busyOps.has(provider)) throw fail('busy')

    if (!state.probed || state.program !== 'ok') {
      await recheck(provider, { checkAuth: false })
    }
    if (state.program !== 'ok') throw fail(state.program)

    state.signingIn = true
    state.lastError = undefined
    const controller = new AbortController()
    const runner =
      provider === 'chatgpt-plan'
        ? runCodexSignInBackground(state, controller)
        : runClaudeSignInBackground(state, controller)

    const tracked = runner.finally(() => {
      if (activeSignInPromises.get(provider) === tracked) {
        activeSignInPromises.delete(provider)
      }
    })
    activeSignInPromises.set(provider, tracked)
    return getPlansStatus()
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
    const before = backendSignatureOf(state)
    try {
      if (!state.probed) {
        const probe = await probeProgram(provider, {
          ...probeOptions,
          dataDir,
          env: typeof env === 'function' ? env() : env,
          platform,
        })
        applyProgramResult(state, probe)
      }
      if (state.program === 'ok') {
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
      }
      state.signedIn = false
      state.email = undefined
      state.planName = undefined
      state.lastError = undefined
    } finally {
      busyOps.delete(provider)
    }
    if (backendSignatureOf(state) !== before) {
      await Promise.resolve(onStateChange(provider)).catch(() => {})
    }
    return getPlansStatus()
  }

  async function waitForSignIn(provider) {
    requireProvider(provider)
    const pending = activeSignInPromises.get(provider)
    if (pending) await pending
    return getPlansStatus()
  }

  /** Terminate all processes spawned by this manager (call on app before-quit / will-quit). */
  async function dispose() {
    disposed = true
    await Promise.allSettled([...activeCancels.values()].map((cancel) => cancel()))
    await Promise.allSettled(
      [...activeChildren].map((child) => terminateProcessTree(child, platform, { spawnImpl }))
    )
    activeChildren.clear()
    await Promise.allSettled([...activeSignInPromises.values()])
  }

  return {
    getPlansStatus,
    getBackendPayload,
    recheck,
    recheckAll,
    signIn,
    cancelSignIn,
    signOut,
    waitForSignIn,
    dispose,
    activeProcessCount: () => activeChildren.size,
  }
}

module.exports = {
  CODEX_AUTH_HOST,
  CODEX_LOGIN_TIMEOUT_MS,
  CLAUDE_LOGIN_TIMEOUT_MS,
  isAllowedCodexAuthUrl,
  parseCodexAccountReply,
  parseClaudeStatusOutput,
  terminateProcessTree,
  createPlanSignInManager,
}
