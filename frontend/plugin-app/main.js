// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { createSSRApp } from 'vue'
import '@plugin-sdk'
import App from './App.vue'
import { i18n } from '@/i18n'
import { installUniDialogBridge } from '@/utils/dialog.js'
import { vAwdModal } from '@/utils/modalEscape.js'
export function createApp() {
  const app = createSSRApp(App)
  app.use(i18n)
  // Host components in plugin bundles (e.g. MeetingRecordingPanel in voice) use v-awd-modal:
  // Esc closes the topmost hand-drawn modal and focus returns to its trigger (dev-board#2154).
  app.directive('awd-modal', vAwdModal)
  // Plugin confirms and option sheets use the host's AwdDialog look, not uni's stock modal. If the
  // dialog can't mount, uni's own (word-break-fixed) modal shows instead (utils/dialog.js ready()).
  installUniDialogBridge()
  return { app }
}
