// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-FileCopyrightText: 2026 Lovecast Inc.
// SPDX-License-Identifier: AGPL-3.0-or-later AND MIT
/*
 * Ported from Orca (https://github.com/stablyai/orca), commit a4bea46f4157784d25643d6ab25132f5b726e325:
 *   src/main/power/macos-system-sleep-assertion.ts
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
const { spawn: nodeSpawn } = require('node:child_process')

const RETRY_MS = 30_000
// Consecutive failures double the retry delay up to this many base delays.
const MAX_RETRY_BACKOFF_FACTOR = 16

/** Holds macOS awake through caffeinate, which also ends by itself when this process dies (-w). */
class MacosSystemSleepAssertion {
  constructor({ logger = console, now = Date.now, onUnexpectedFailure = () => {}, spawn = nodeSpawn } = {}) {
    Object.assign(this, { logger, now, onUnexpectedFailure, spawn })
    this.child = null
    this.retryNotBefore = null
    this.retryTimer = null
    this.lastFailureKey = null
    this.consecutiveFailures = 0
    this.childCleanups = new WeakMap()
    this.childStartedAt = new WeakMap()
  }

  start() {
    if (this.child) return true
    if (this.retryNotBefore !== null && this.now() < this.retryNotBefore) {
      this.scheduleRetry()
      return false
    }
    let child
    try {
      child = this.spawn('/usr/bin/caffeinate', ['-i', '-s', '-w', String(process.pid)], { stdio: 'ignore' })
    } catch (error) {
      this.handleFailure('spawn-error', error)
      return false
    }
    this.child = child
    const onError = (error) => this.handleChildFailure(child, `error:${error.message}`, error)
    const onExit = (code, signal) => this.handleChildFailure(child, `exit:${code}:${signal}`, { code, signal })
    this.childCleanups.set(child, () => {
      child.off('error', onError)
      child.off('exit', onExit)
    })
    child.on('error', onError)
    child.on('exit', onExit)
    this.childStartedAt.set(child, this.now())
    this.resetRetrySuppression()
    return true
  }

  stop() {
    this.resetRetrySuppression()
    this.resetFailureStreak()
    if (!this.child) return
    const child = this.child
    this.child = null
    this.detachChildListeners(child)
    try {
      child.kill()
    } catch (error) {
      if (error?.code !== 'ESRCH') this.logger.warn('[keep-awake] failed to stop macOS system sleep assertion', error)
    }
  }

  handleChildFailure(child, failureKey, details) {
    // One failure per child: 'error' and 'exit' can both arrive.
    this.detachChildListeners(child)
    if (this.child === child) this.child = null
    // A spawn proves nothing; only a child that outlived the retry window counts as recovered.
    if (this.now() - this.childStartedAt.get(child) >= RETRY_MS) this.resetFailureStreak()
    this.handleFailure(failureKey, details)
  }

  detachChildListeners(child) {
    this.childCleanups.get(child)?.()
    this.childCleanups.delete(child)
  }

  handleFailure(failureKey, details) {
    if (this.lastFailureKey !== failureKey) this.logger.warn('[keep-awake] macOS system sleep assertion failed', failureKey, details)
    this.lastFailureKey = failureKey
    this.consecutiveFailures += 1
    this.retryNotBefore = this.now() + RETRY_MS * Math.min(2 ** (this.consecutiveFailures - 1), MAX_RETRY_BACKOFF_FACTOR)
    this.scheduleRetry()
    this.onUnexpectedFailure()
  }

  scheduleRetry() {
    if (this.retryNotBefore === null || this.retryTimer) return
    this.retryTimer = setTimeout(() => {
      this.retryTimer = null
      this.onUnexpectedFailure()
    }, Math.max(0, this.retryNotBefore - this.now()))
    this.retryTimer.unref?.()
  }

  resetRetrySuppression() {
    this.retryNotBefore = null
    clearTimeout(this.retryTimer)
    this.retryTimer = null
  }

  resetFailureStreak() {
    this.lastFailureKey = null
    this.consecutiveFailures = 0
  }
}

module.exports = { MacosSystemSleepAssertion }
