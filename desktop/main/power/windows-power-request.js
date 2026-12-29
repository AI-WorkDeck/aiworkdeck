// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-FileCopyrightText: 2026 Lovecast Inc.
// SPDX-License-Identifier: AGPL-3.0-or-later AND MIT
/*
 * Ported from Orca (https://github.com/stablyai/orca), commit a4bea46f4157784d25643d6ab25132f5b726e325:
 *   src/main/power/windows-power-request.ts
 *   native/windows-power/index.js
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
const path = require('node:path')

const POWER_REQUEST_SYSTEM = 1
const POWER_REQUEST_DISPLAY = 2
const POWER_REQUEST_EXECUTION = 4
const RETRY_MS = 30_000
// Consecutive refusals double the retry delay up to this many base delays.
const MAX_RETRY_BACKOFF_FACTOR = 16

// Built by scripts/build-windows-power.js for x64 and arm64: both shells of the installer share one resources folder.
const loadPackagedAddon = () => require(path.join(process.resourcesPath, 'windows-power', process.arch, 'orca_windows_power.node'))

/**
 * Keeps this Windows computer awake with its own power request; start() reports whether Windows granted it.
 * Electron's powerSaveBlocker does not make a system request on Windows 11 (measured on Electron 45.1.0:
 * app suspension gives only EXECUTION, display sleep only DISPLAY), so a locked screen would still sleep.
 */
class WindowsPowerRequestAssertion {
  constructor({ reason, powerMonitor, logger = console, onUnexpectedFailure = () => {}, loadAddon = loadPackagedAddon }) {
    Object.assign(this, { reason, powerMonitor, logger, onUnexpectedFailure, loadAddon })
    this.native = null
    this.addonUnavailable = false
    this.modernStandby = null
    this.request = null
    this.retryTimer = null
    this.refusals = 0
    this.lastRefusal = null
    this.renew = () => {
      this.release()
      if (!this.start()) this.onUnexpectedFailure()
    }
  }

  start() {
    // A pending retry means Windows just refused; do not hammer it.
    if (this.request || this.retryTimer) return this.request !== null
    if (!this.probe()) return false
    // System survives a dark or locked screen; execution keeps this process running in standby.
    const types = POWER_REQUEST_SYSTEM | POWER_REQUEST_EXECUTION
    // Modern Standby starts when the display goes off; hardware we cannot read counts as Modern Standby.
    this.request = (this.modernStandby !== false && this.acquire(types | POWER_REQUEST_DISPLAY)) || this.acquire(types)
    if (!this.request) {
      this.scheduleRetry()
      return false
    }
    this.refusals = 0
    this.lastRefusal = null
    // Windows may end the request on sleep entry, and on battery after the sleep timeout.
    this.powerMonitor.on('resume', this.renew)
    this.powerMonitor.on('on-ac', this.renew)
    return true
  }

  stop() {
    clearTimeout(this.retryTimer)
    this.retryTimer = null
    this.refusals = 0
    this.release()
  }

  /** What Electron should hold instead: only confirmed Modern Standby needs the display kept on. */
  fallbackBlockerType() {
    return this.modernStandby ? 'prevent-display-sleep' : 'prevent-app-suspension'
  }

  release() {
    this.powerMonitor.off('resume', this.renew)
    this.powerMonitor.off('on-ac', this.renew)
    if (this.request) this.native.releasePowerRequest(this.request)
    this.request = null
  }

  acquire(types) {
    try {
      return this.native.acquirePowerRequest(this.reason, types)
    } catch (error) {
      if (this.lastRefusal !== String(error)) this.logger.warn('[keep-awake] Windows refused a power request', error)
      this.lastRefusal = String(error)
      return null
    }
  }

  probe() {
    if (this.native || this.addonUnavailable) return !this.addonUnavailable
    try {
      const native = this.loadAddon()
      this.modernStandby = native.isModernStandbyCapable()
      this.native = native
      return true
    } catch (error) {
      this.addonUnavailable = true
      this.logger.warn('[keep-awake] Windows power requests are unavailable', error)
      return false
    }
  }

  scheduleRetry() {
    const delay = RETRY_MS * Math.min(2 ** this.refusals, MAX_RETRY_BACKOFF_FACTOR)
    this.refusals += 1
    this.retryTimer = setTimeout(() => {
      this.retryTimer = null
      this.onUnexpectedFailure()
    }, delay)
    this.retryTimer.unref?.()
  }
}

module.exports = { WindowsPowerRequestAssertion }
