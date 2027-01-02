// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { voice, TTS_TIMEOUT_MS } from './api.js'
export const host = { model: null, services: { ensure: () => voice('ensure', {}, { timeoutMs: TTS_TIMEOUT_MS }) } }
export async function initializeHost() {
  if ((await voice('capabilities')).desktop) host.model = {
    status: () => voice('modelStatus'), cancel: id => voice('modelCancel', { id }),
    download: () => voice('componentInstall', { packId: 'asr-runtime' }),
    onProgress: callback => window.awd.events.on('speech.progress', callback),
  }
}
