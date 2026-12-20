// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
window.mock = { state: { scopeToken: 'fixture-scope', enabled: false, configured: false }, calls: [], error: '', delay: 0, generation: 1 }
export const getApiBaseUrl = () => 'http://fixture.invalid'
export const getCloudAccountGeneration = () => window.mock.generation
export const getCurrentUser = () => ({ id: window.mock.generation })
export const getCourtListener = async () => ({ ...window.mock.state })
export const saveCourtListener = async (data, scope) => {
  window.mock.calls.push({ action: 'save', data, scope })
  const state = { ...window.mock.state }
  if (data.token) state.configured = true
  if (data.enabled != null) state.enabled = data.enabled
  if (data.clearToken) { state.enabled = false; state.configured = false }
  window.mock.state = state
  if (window.mock.delay) await new Promise(resolve => setTimeout(resolve, window.mock.delay))
  return { ...state }
}
export const testCourtListener = async scope => {
  window.mock.calls.push({ action: 'test', scope })
  if (window.mock.pauseTest) await new Promise(resolve => { window.finishProbe = resolve })
  if (window.mock.error) throw { data: { errorCode: window.mock.error } }
  return { ...window.mock.state, tested: true }
}

// Render the real MCP panel and its sibling cards; unrelated mutations must not run.
export const getMcpConnections = async () => ({ scopeToken: 'fixture-scope', presets: [], connections: [
  { id: 'fixture-mcp', name: 'Acme Research', source: 'custom', transport: 'streamable-http', url: 'https://example.invalid/mcp', enabled: false, configured: false, tools: [] },
] })
export const getLocalMcpServerStatus = async () => ({ code: 0, enabled: false })
const unexpected = () => { throw new Error('Unexpected MCP fixture operation') }
export { unexpected as saveMcpConnection, unexpected as testMcpConnection, unexpected as setMcpConnectionEnabled,
  unexpected as deleteMcpConnection, unexpected as previewMcpImport, unexpected as importMcpConnections,
  unexpected as authorizeMcpConnection, unexpected as disconnectMcpOAuth, unexpected as enableLocalMcpServer,
  unexpected as disableLocalMcpServer, unexpected as copyToClipboard }
