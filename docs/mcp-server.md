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

**Windsurf** (`~/.codeium/windsurf/mcp_config.json`; current Devin Desktop builds use `~/.config/devin/mcp_config.json`).
Windsurf speaks HTTP, so no bridge is needed:

```json
{ "mcpServers": { "aiworkdeck": { "serverUrl": "http://127.0.0.1:5269/mcp", "headers": { "Authorization": "Bearer awdm_..." } } } }
```

**Zed** (`~/.config/zed/settings.json`). Zed also speaks HTTP, under `context_servers`:

```json
{ "context_servers": { "aiworkdeck": { "url": "http://127.0.0.1:5269/mcp", "headers": { "Authorization": "Bearer awdm_..." } } } }
```

Zed sends `clientInfo.name: "Zed"`, so its proposals are signed `Zed · MCP`. A stdio entry pointing at the bridge
(below) works too; use the flat `"command"` / `"args"` / `"env"` form — the older nested `command.path` object
form is rejected by current Zed.

**Cline** (VS Code extension): in the Cline panel choose **MCP Servers → Configure MCP Servers** and add the
bridge as a stdio server. The settings file lives in the extension's own storage, not in your workspace, so open
it from the panel rather than creating one:

```json
{ "mcpServers": { "aiworkdeck": { "command": "node", "args": ["/path/to/aiworkdeck/tools/mcp-stdio-bridge/bridge.mjs"], "env": { "AWD_MCP_TOKEN": "awdm_...", "AWD_MCP_URL": "http://127.0.0.1:5269/mcp" } } } }
```

Cline sends `clientInfo.name: "Cline"`, so its proposals are signed `Cline · MCP`. It can also connect without
the bridge as a remote server (`"url"`, `"headers"`, and `"type": "streamableHttp"`).

**Continue**: add an `mcpServers` entry in `~/.continue/config.yaml` that runs the bridge the same way; Continue
signs its proposals `continue-client · MCP`.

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

| Symptom | Cause and fix |
|---|---|
| Client reports the server is unreachable (bridge error `-32000`) | AI WorkDeck is not running, or the MCP service is off: **Settings → MCP → Turn on**. |
| `Token rejected` (`-32001`) | The token was rotated or pasted wrong. Turning the service on again issues a new token; copy that one. |
| `The MCP server is off` (`-32002`) | Wrong port or URL; copy the exact URL from the panel. |
| Bridge exits at once with `set AWD_MCP_TOKEN` | The `env` block is missing from the client config (stdio clients). |
| `AWD_MCP_URL must be a loopback http URL` | The bridge only forwards to loopback `http://` URLs, by design; it refuses https and LAN addresses. |
| Proposals are signed `mcp-stdio-bridge · MCP` | The client sent no `clientInfo.name` in `initialize`, so the bridge cannot attribute it. Use a client build that sends one. |

## Security notes

- Requests need `Authorization: Bearer awdm_...` (constant-time check; only a SHA-256 of the token is stored).
- Any request with an `Origin` header is refused, so web pages cannot reach the server through the browser.
- Messages over 4 MB are refused (HTTP 413).
- In desktop local mode the local API is not authenticated for other processes on the same computer; the token is an
  explicit opt-in and a revocable credential for MCP clients, not a boundary against local malware.

Design notes: [docs/plans/stella-alignment/mcp-server.md](plans/stella-alignment/mcp-server.md).
