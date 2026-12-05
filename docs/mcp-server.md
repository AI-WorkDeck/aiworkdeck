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

**Windsurf** (Cascade → MCP → **Open MCP config file**; the app keeps it in `~/.config/devin/mcp_config.json`,
`%AppData%\devin\mcp_config.json` on Windows):

```json
{ "mcpServers": { "aiworkdeck": { "command": "node", "args": ["/path/to/aiworkdeck/tools/mcp-stdio-bridge/bridge.mjs"], "env": { "AWD_MCP_TOKEN": "awdm_...", "AWD_MCP_URL": "http://127.0.0.1:5269/mcp" } } } }
```

**Zed** (`settings.json` → `context_servers`, or **Settings → AI → MCP Servers → Add Server**):

```json
{ "context_servers": { "aiworkdeck": { "command": "node", "args": ["/path/to/aiworkdeck/tools/mcp-stdio-bridge/bridge.mjs"], "env": { "AWD_MCP_TOKEN": "awdm_...", "AWD_MCP_URL": "http://127.0.0.1:5269/mcp" } } } }
```

**Cline** (**MCP Servers → Configure → Configure MCP Servers**; CLI: `~/.cline/data/settings/cline_mcp_settings.json`):

```json
{ "mcpServers": { "aiworkdeck": { "command": "node", "args": ["/path/to/aiworkdeck/tools/mcp-stdio-bridge/bridge.mjs"], "env": { "AWD_MCP_TOKEN": "awdm_...", "AWD_MCP_URL": "http://127.0.0.1:5269/mcp" }, "disabled": false, "autoApprove": [] } } }
```

Those three start the bridge themselves, so the token belongs in the entry's `env`, not in your shell. All three also
accept the HTTP endpoint directly (`url` + `headers`; Cline needs `"type": "streamableHttp"`, Windsurf `serverUrl`);
the endpoint answers POST only and opens no SSE stream, so use the bridge where a client insists on one.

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

## Troubleshooting

- **`AI WorkDeck is not reachable at http://127.0.0.1:5269/mcp`** — the app is not running, or the MCP service is off;
  the bridge answers requests with `-32000`. Start the app and turn the service on.
- **`Token rejected`** (`-32001`) — turning the service on again issues a new token and revokes the old one. Paste the
  new `awdm_...` into the client entry and restart the client.
- **`The MCP server is off`** (`-32002`) — the endpoint only exists in desktop (local) mode, with the service on.
- **No tools, no error** — GUI clients start the bridge with their own environment: put `AWD_MCP_TOKEN` and
  `AWD_MCP_URL` in the entry's `env`, and give `bridge.mjs` an absolute path (the `node` on a GUI client's `PATH` is
  not your shell's).
- **Signature says `mcp-stdio-bridge`** — that client sent no `clientInfo.name` in `initialize`, so the bridge signs
  with its own name. Names are cut to letters, digits, `.`, `_`, `-` (max 40 chars), so `@cline/core` becomes
  `clinecore`.

## Security notes

- Requests need `Authorization: Bearer awdm_...` (constant-time check; only a SHA-256 of the token is stored).
- Any request with an `Origin` header is refused, so web pages cannot reach the server through the browser.
- Messages over 4 MB are refused (HTTP 413).
- In desktop local mode the local API is not authenticated for other processes on the same computer; the token is an
  explicit opt-in and a revocable credential for MCP clients, not a boundary against local malware.

Design notes: [docs/plans/stella-alignment/mcp-server.md](plans/stella-alignment/mcp-server.md).
