// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 本机 MCP 服务器的 stdio 桥接（dev-board#1942）：打包态随应用放在 resources/mcp-stdio-bridge/bridge.mjs，
// 由应用自带的 Electron 以 Node 方式运行（ELECTRON_RUN_AS_NODE=1），用户不需要装 Node、也不需要源码。
// 设置页据此生成 Claude Desktop 等 stdio 客户端的配置片段。
const path = require('path')

function mcpBridgeCommand({ packaged, resourcesPath, projectRoot, execPath }) {
  const script = packaged
    ? path.join(resourcesPath, 'mcp-stdio-bridge', 'bridge.mjs')
    : path.join(projectRoot, 'tools', 'mcp-stdio-bridge', 'bridge.mjs')
  return { command: execPath, args: [script], env: { ELECTRON_RUN_AS_NODE: '1' } }
}

module.exports = { mcpBridgeCommand }
