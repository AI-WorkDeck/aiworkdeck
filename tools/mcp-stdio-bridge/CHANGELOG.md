<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Changelog: @aiworkdeck/mcp-stdio-bridge

## 0.1.2 (unreleased)

- Inside the desktop app the bridge takes the app name and the default port from the app's `brand.json`. The npm package keeps its values, now in `package.json`.
- `package.json` carries `mcpName: io.github.AI-WorkDeck/aiworkdeck`, so the official MCP Registry can verify the npm package; `server.json` describes the server for the registry. No change to the bridge itself.

## 0.1.1 (2026-12-10)

- `npx -y @aiworkdeck/mcp-stdio-bridge` starts the bridge; the package ships its LICENSE and is published with npm provenance.
