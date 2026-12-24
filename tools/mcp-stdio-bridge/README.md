<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# @aiworkdeck/mcp-stdio-bridge

Zero-dependency stdio bridge to the [AI WorkDeck](https://github.com/AI-WorkDeck/aiworkdeck) local [MCP](https://modelcontextprotocol.io) server.

Connects stdio-only MCP clients (Claude Desktop, Grok Build (formerly Cursor), and custom agents) to the AI WorkDeck desktop workbench running on your computer, allowing an external coding or reasoning agent to read project files and propose structured edits to `.docx` Word documents that land as **precise tracked changes** (`w:ins` / `w:del`) for human review.

This npm package is for AI WorkDeck. A desktop app built from this repository under another brand brings its own copy of the bridge, which knows that app's name and port; use the configuration snippet the app shows, or set `AWD_MCP_URL`.

## Requirements

- [AI WorkDeck desktop](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest) running locally with **Local MCP service** turned on (**Settings → External Tool Connections (MCP)**).
- Node.js 18+ (note: the desktop app also bundles this bridge internally, so Node.js is not required if you copy the in-app configuration snippet).

## Usage

```json
{
  "mcpServers": {
    "aiworkdeck": {
      "command": "npx",
      "args": ["-y", "@aiworkdeck/mcp-stdio-bridge@0.1.2"],
      "env": {
        "AWD_MCP_TOKEN": "awdm_...",
        "AWD_MCP_URL": "http://127.0.0.1:5269/mcp"
      }
    }
  }
}
```

## Security

- Accepts loopback HTTP URLs only (`127.0.0.1`, `localhost`, `[::1]`) — your bearer token never leaves the machine.
- Forwards the client name from `initialize` so proposed tracked changes are attributed to the originating MCP client (e.g. `Claude Desktop · MCP`).
- Proposals never overwrite files directly; every change requires explicit review inside AI WorkDeck.

Full protocol and tool documentation: [docs/mcp-server.md](https://github.com/AI-WorkDeck/aiworkdeck/blob/master/docs/mcp-server.md).
