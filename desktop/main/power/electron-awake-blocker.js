// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-FileCopyrightText: 2026 Lovecast Inc.
// SPDX-License-Identifier: AGPL-3.0-or-later AND MIT
/*
 * Ported from Orca (https://github.com/stablyai/orca), commit a4bea46f4157784d25643d6ab25132f5b726e325:
 *   src/main/power/electron-awake-blocker.ts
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

/** Electron's powerSaveBlocker, the stand-in when no native hold is available; start() reports whether it is really held. */
class ElectronAwakeBlocker {
  constructor(blocker, logger = console) {
    this.blocker = blocker
    this.logger = logger
    this.held = null
  }

  start(type) {
    if (this.held && this.held.type !== type) this.stop()
    if (this.reconcile()) return true
    try {
      this.held = { id: this.blocker.start(type), type }
      return this.reconcile()
    } catch (error) {
      this.logger.warn('[keep-awake] failed to start blocker', error)
      return false
    }
  }

  stop() {
    if (!this.held) return
    try {
      this.blocker.stop(this.held.id)
    } catch (error) {
      this.logger.warn('[keep-awake] failed to stop blocker', error)
    }
    this.reconcile()
  }

  reconcile() {
    if (!this.held) return false
    try {
      const isStarted = this.blocker.isStarted(this.held.id)
      if (!isStarted) this.held = null
      return isStarted
    } catch (error) {
      this.logger.warn('[keep-awake] failed to reconcile blocker', error)
      return true
    }
  }
}

module.exports = { ElectronAwakeBlocker }
