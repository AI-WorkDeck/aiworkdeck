<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Use AI WorkDeck from Claude Code, Cursor and other MCP clients

AI WorkDeck runs a local [MCP](https://modelcontextprotocol.io) server. When you turn it on, an agent on your own
computer (Claude Code, Cursor, Codex, or any MCP client, whatever model it runs: Claude, GPT, DeepSeek...) can read
your projects and **propose** edits to Word documents. Proposals never touch the file. You review them in AI WorkDeck,
and an accepted proposal lands in the document as tracked changes (`w:ins` / `w:del`), signed with the client's
name (for example `Claude Code · MCP`), so you can still accept or reject each change in the document. The review
panel counts these as AI changes (next to AI WorkDeck's own), labelled with the client, never as a colleague's.

## 1. Turn it on

AI WorkDeck desktop → **Settings → MCP → Local MCP service → Turn on**. The panel shows a token (`awdm_...`) and
copy-ready snippets. The token is shown once; turning it on again issues a new token and the old one stops working.
Turning it off removes the endpoint.

The endpoint is `http://127.0.0.1:<port>/mcp` (the desktop app normally uses port 5269; the panel shows the exact URL).
It only listens on this computer and only exists in desktop (local) mode.

## 2. Connect a client

**Claude Code** (copy the command from the panel):

```bash
claude mcp add --transport http aiworkdeck http://127.0.0.1:5269/mcp --header "Authorization: Bearer awdm_..."
```

**Cursor** (`~/.cursor/mcp.json`, also in the panel):

```json
{ "mcpServers": { "aiworkdeck": { "url": "http://127.0.0.1:5269/mcp", "headers": { "Authorization": "Bearer awdm_..." } } } }
```

**Codex** (`~/.codex/config.toml`, also in the panel).

**Windsurf** (`~/.codeium/windsurf/mcp_config.json`):

```json
{
  "mcpServers": {
    "aiworkdeck": {
      "serverUrl": "http://127.0.0.1:5269/mcp",
      "headers": { "Authorization": "Bearer awdm_..." }
    }
  }
}
```

Windsurf connects over HTTP, so no bridge is needed. Proposals are signed `windsurf · MCP` in the document.

**Zed** (`~/.config/zed/settings.json`; uses the stdio bridge because Zed's context-server protocol is stdio-only):

```json
{
  "context_servers": {
    "aiworkdeck": {
      "command": {
        "path": "/Applications/AI WorkDeck.app/Contents/MacOS/AI WorkDeck",
        "args": ["/Applications/AI WorkDeck.app/Contents/Resources/mcp-stdio-bridge/bridge.mjs"],
        "env": {
          "ELECTRON_RUN_AS_NODE": "1",
          "AWD_MCP_TOKEN": "awdm_...",
          "AWD_MCP_URL": "http://127.0.0.1:5269/mcp"
        }
      }
    }
  }
}
```

On Linux replace `/Applications/AI WorkDeck.app/Contents/MacOS/AI WorkDeck` with the path to the installed binary
and `/Applications/AI WorkDeck.app/Contents/Resources/mcp-stdio-bridge/bridge.mjs` with the bundled bridge path.
Zed sends `clientInfo.name: "Zed"`, so proposals are signed `Zed · MCP`.

**Cline** (VS Code extension; open the Cline sidebar → **MCP Servers** → **Edit Configuration**, or add directly to
`cline_mcp_settings.json` in the workspace `.vscode/` folder):

```json
{
  "mcpServers": {
    "aiworkdeck": {
      "command": "node",
      "args": ["/Applications/AI WorkDeck.app/Contents/Resources/mcp-stdio-bridge/bridge.mjs"],
      "env": {
        "AWD_MCP_TOKEN": "awdm_...",
        "AWD_MCP_URL": "http://127.0.0.1:5269/mcp"
      }
    }
  }
}
```

Cline sends `clientInfo.name: "cline"`, so proposals are signed `cline · MCP`. Use the same Node 18+ binary
requirement as the other stdio clients. Continue (the VS Code extension) uses the identical configuration format and
signs proposals as `continue`.

**Clients that only speak stdio** (Claude Desktop and others): the panel also shows a ready
`claude_desktop_config.json` snippet. It runs the bridge that ships inside the app with the app's own runtime, so you
do not need Node.js or a source checkout:

```json
{
  "mcpServers": {
    "aiworkdeck": {
      "command": "/Applications/AI WorkDeck.app/Contents/MacOS/AI WorkDeck",
      "args": ["/Applications/AI WorkDeck.app/Contents/Resources/mcp-stdio-bridge/bridge.mjs"],
      "env": { "ELECTRON_RUN_AS_NODE": "1", "AWD_MCP_TOKEN": "awdm_...", "AWD_MCP_URL": "http://127.0.0.1:5269/mcp" }
    }
  }
}
```

From a source checkout you can run the same zero-dependency bridge with Node 18+:
`node tools/mcp-stdio-bridge/bridge.mjs` with the same two `AWD_MCP_*` variables.

The bridge only talks to loopback URLs and signs proposals with the client name it receives in `initialize`.

## 3. Tools

| Tool | Access | What it does |
|---|---|---|
| `list_projects` | read | Projects you can read |
| `list_project_files` | read | Files of a project, with `fileId` |
| `read_file` | read | Plain text of a file (no OCR, no cloud calls) plus its `version` |
| `search_project` | read | Full-text search in a project |
| `propose_revision` | write (proposal only) | Queue edits to a `.docx`/`.doc` for review |

Plus a set of read-only AI WorkDeck tools (memory, tasks, evidence...) listed by `tools/list`.

`propose_revision(fileId, baseVersion, edits[{find, replace, reason}])`:

- `baseVersion` is the `version` from `read_file`. If the file changed since, the proposal is refused; read it again.
- Each `find` must match **exactly one** place in the document text (checked in order, as the edits will be applied).
  A missing or ambiguous `find` refuses the whole proposal with one line per bad edit, for example
  `edits[1]: find matches 2 places; include surrounding words so it matches exactly one`.
- `replace` may be empty to delete. Up to 50 edits per proposal; `find` ≤ 2,000 characters, `replace` ≤ 20,000,
  `reason` ≤ 500; 20 pending proposals per file.
- You need write access to the project.

## 4. Review

Files with pending proposals show a badge in the file tree. Open the file: the bar above the editor lists each
proposal with its source and edits. **Accept** applies the edits as tracked changes (all or nothing; a stale proposal
is not applied), **Reject** deletes the proposal.

## 5. Troubleshooting

| Symptom | Likely cause | Fix |
|---|---|---|
| Connection refused / client can't reach the server | MCP server is off | AI WorkDeck → Settings → MCP → Turn on |
| Token rejected (401) | Token was rotated or never entered | Copy the new token from the panel; turning the server on again issues a fresh one |
| Server not found (404) | URL or port mismatch | Confirm the port in the panel matches your config (default 5269) |
| Proposals appear as an unknown author | Client sent a blank or stripped `clientInfo.name` | Set `clientInfo.name` explicitly in the client's init config |
| Windsurf can't connect | Windsurf may require `serverUrl` (not `url`) | Use `"serverUrl"` in `mcp_config.json`, not `"url"` |
| Zed: bridge exits immediately | `AWD_MCP_TOKEN` not set | Ensure the `env` block includes `AWD_MCP_TOKEN` |
| Cline: "command not found" | Node.js not on PATH | Use the absolute path to `node` in `"command"`, e.g. `/usr/local/bin/node` |
| stdio bridge: `AWD_MCP_URL must be a loopback http URL` | HTTPS or external URL set | The bridge only forwards to loopback; use `http://127.0.0.1:<port>/mcp` |

## Security notes

- Requests need `Authorization: Bearer awdm_...` (constant-time check; only a SHA-256 of the token is stored).
- Any request with an `Origin` header is refused, so web pages cannot reach the server through the browser.
- Messages over 4 MB are refused (HTTP 413).
- In desktop local mode the local API is not authenticated for other processes on the same computer; the token is an
  explicit opt-in and a revocable credential for MCP clients, not a boundary against local malware.

Design notes: [docs/plans/stella-alignment/mcp-server.md](plans/stella-alignment/mcp-server.md).
