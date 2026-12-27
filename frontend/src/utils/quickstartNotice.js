// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Runtime helpers for quickstart page notices (dev-board#1940):
//   - Distinguishes pre-built sample demo data (revisions, evidence links, diverging draft)
//     from live AI generation so the UI always displays a visible "Sample / 示例" notice;
//   - Detects quickstart editor setup/verification failure so the UI explains read-only
//     preview mode without ever attempting to load unverified engine files.

export const DEMO_PROJECT_NAMES = Object.freeze([
  '演示案件：买卖合同纠纷（AI WorkDeck 5 分钟演示）',
  'Demo matter: equipment supply dispute (AI WorkDeck 5-minute demo)',
  '演示案件：买卖合同纠纷',
])

export function readQuickstartRuntimeStatus() {
  let injected = null
  try {
    // eslint-disable-next-line no-undef
    if (typeof __AWD_QUICKSTART_STATUS__ !== 'undefined' && __AWD_QUICKSTART_STATUS__) {
      // eslint-disable-next-line no-undef
      injected = __AWD_QUICKSTART_STATUS__
    }
  } catch {
    // ignore
  }
  let env = null
  try {
    if (typeof import.meta !== 'undefined' && import.meta.env) {
      env = import.meta.env
    }
  } catch {
    // ignore
  }
  return {
    quickstart: Boolean(injected?.quickstart || env?.VITE_QUICKSTART_SAMPLE_DEMO === '1' || env?.VITE_QUICKSTART_EDITOR_DEGRADED === '1'),
    sampleDemo: Boolean(injected?.sampleDemo || env?.VITE_QUICKSTART_SAMPLE_DEMO === '1'),
    editorDegraded: Boolean(injected?.editorDegraded || env?.VITE_QUICKSTART_EDITOR_DEGRADED === '1'),
  }
}

export function isQuickstartEditorDegraded(statusOverride) {
  const status = statusOverride || readQuickstartRuntimeStatus()
  return Boolean(status?.editorDegraded)
}

export function isQuickstartSampleProject(project, statusOverride) {
  const name = typeof project?.name === 'string' ? project.name.trim() : ''
  if (!name) return false
  if (DEMO_PROJECT_NAMES.includes(name)) return true
  const status = statusOverride || readQuickstartRuntimeStatus()
  return Boolean(status?.sampleDemo)
}
