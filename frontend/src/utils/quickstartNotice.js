// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Runtime helpers for quickstart page notices (dev-board#1940):
//   - Distinguishes pre-built sample demo data (revisions, evidence links, diverging draft)
//     from live AI generation so the UI always displays a visible "Sample / 示例" notice,
//     but ONLY on the project seed-demo.mjs created. Its id is the single source: seed-demo
//     prints it, quickstart.sh exports it as VITE_QUICKSTART_DEMO_PROJECT_ID, and the
//     quickstart Vite plugin injects it. Projects the user creates are never labelled;
//   - Detects quickstart editor setup/verification failure so the UI explains read-only
//     preview mode without ever attempting to load unverified engine files.

export function normalizeDemoProjectId(raw) {
  const id = raw === undefined || raw === null ? '' : String(raw).trim()
  return /^\d+$/.test(id) ? id : ''
}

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
  // Read individual import.meta.env.<KEY> properties (dot notation, not bare import.meta.env or ?.)
  // so Vite statically replaces only these keys instead of serializing the whole env object.
  let sampleDemoEnv = false
  let editorDegradedEnv = false
  let demoProjectIdEnv = ''
  try {
    sampleDemoEnv = import.meta.env.VITE_QUICKSTART_SAMPLE_DEMO === '1'
    editorDegradedEnv = import.meta.env.VITE_QUICKSTART_EDITOR_DEGRADED === '1'
    demoProjectIdEnv = import.meta.env.VITE_QUICKSTART_DEMO_PROJECT_ID || ''
  } catch {
    // ignore
  }
  return {
    quickstart: Boolean(injected?.quickstart || sampleDemoEnv || editorDegradedEnv),
    sampleDemo: Boolean(injected?.sampleDemo || sampleDemoEnv),
    editorDegraded: Boolean(injected?.editorDegraded || editorDegradedEnv),
    demoProjectId: normalizeDemoProjectId(injected?.demoProjectId || demoProjectIdEnv),
  }
}

export function isQuickstartEditorDegraded(statusOverride) {
  const status = statusOverride || readQuickstartRuntimeStatus()
  return Boolean(status?.editorDegraded)
}

export function isQuickstartSampleProject(project, statusOverride) {
  const status = statusOverride || readQuickstartRuntimeStatus()
  if (!status?.sampleDemo) return false
  const demoId = normalizeDemoProjectId(status.demoProjectId)
  const projectId = normalizeDemoProjectId(project?.id)
  return Boolean(demoId && projectId && demoId === projectId)
}
