<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Use AI WorkDeck from Claude Code, Grok Build (formerly Cursor), VS Code, Windsurf, Zed, Cline and other MCP clients

[![AI-WorkDeck/aiworkdeck MCP server](https://glama.ai/mcp/servers/AI-WorkDeck/aiworkdeck/badges/score.svg)](https://glama.ai/mcp/servers/AI-WorkDeck/aiworkdeck)

AI WorkDeck runs a local [MCP](https://modelcontextprotocol.io) server. When you turn it on, an agent on your own
computer (Claude Code, Grok Build (formerly Cursor), Codex, or any MCP client, whatever model it runs: Claude, GPT, DeepSeek...) can read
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

**Grok Build (formerly Cursor)** (`~/.cursor/mcp.json`, also in the panel; the config path is unchanged):

```json
{ "mcpServers": { "aiworkdeck": { "url": "http://127.0.0.1:5269/mcp", "headers": { "Authorization": "Bearer awdm_..." } } } }
```

**Codex** (`~/.codex/config.toml`, also in the panel).

**Windsurf** (`~/.codeium/windsurf/mcp_config.json`; the "Open MCP config file" action in Cascade opens the file your
build reads, `~/.config/devin/mcp_config.json` on newer builds). Windsurf calls the URL field `serverUrl`; click
Refresh in the Cascade panel after saving:

```json
{ "mcpServers": { "aiworkdeck": { "serverUrl": "http://127.0.0.1:5269/mcp", "headers": { "Authorization": "Bearer awdm_..." } } } }
```

**Zed** (`~/.config/zed/settings.json`, or Settings → AI → MCP Servers → Add Remote Server). Zed uses the key
`context_servers`; keep the `Authorization` header, otherwise Zed starts an OAuth flow that this server does not offer:

```json
{ "context_servers": { "aiworkdeck": { "url": "http://127.0.0.1:5269/mcp", "headers": { "Authorization": "Bearer awdm_..." } } } }
```

**Cline** (`cline_mcp_settings.json`: Cline panel → MCP Servers → Configure → Configure MCP Servers; the CLI keeps it at
`~/.cline/data/settings/cline_mcp_settings.json`). Set `type` explicitly, because Cline defaults to the legacy SSE
transport:

```json
{ "mcpServers": { "aiworkdeck": { "type": "streamableHttp", "url": "http://127.0.0.1:5269/mcp", "headers": { "Authorization": "Bearer awdm_..." } } } }
```

**VS Code** (`.vscode/mcp.json` in your workspace). VS Code uses the key `servers`, with `"type": "http"`:

```json
{ "servers": { "aiworkdeck": { "type": "http", "url": "http://127.0.0.1:5269/mcp", "headers": { "Authorization": "Bearer awdm_..." } } } }
```

The stdio bridge below works there too: same `servers` key, with `"type": "stdio"`, `command`, `args` and `env`. Changes proposed from VS Code are signed `VS Code · MCP`.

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

The same bridge is published on npm as [`@aiworkdeck/mcp-stdio-bridge`](https://www.npmjs.com/package/@aiworkdeck/mcp-stdio-bridge)
(releases from 0.1.1 on carry an npm provenance attestation; check with `npm audit signatures`). With Node 18+ use
`"command": "npx", "args": ["-y", "@aiworkdeck/mcp-stdio-bridge@0.1.2"]` and the same two `AWD_MCP_*` variables.

The bridge only talks to loopback URLs and signs proposals with the client name it receives in `initialize`.

## 3. Tools

| Tool | Access | What it does |
|---|---|---|
| `list_projects` | read | Projects you can read |
| `list_project_files` | read | Files of a project, with `fileId` |
| `read_file` | read | Plain text of a file (no OCR, no cloud calls) plus its `version` |
| `search_project` | read | Full-text search in a project |
| `propose_revision` | write (proposal only) | Queue edits to a `.docx`/`.doc` for review |

Plus more AI WorkDeck tools listed by `tools/list`: read-only ones (memory, evidence, search...) and four that change workbench data but never document text (`task_create`, `task_update`, `tag_file`, `create_folder`).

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

The signature is the name the client reports in `initialize`, plus ` · MCP`. Known clients get a friendly name
(`claude-code` → `Claude Code`, `vscode-agent-host` → `VS Code`); other names are kept as sent, including spaces
(`Visual Studio Code · MCP`). Only letters, digits, `.`, `_`, `-` and single spaces are kept, up to 40 characters, and
anything after `/` or `(` (a version, for example) is dropped. A client with no usable name is signed as AI WorkDeck.

## Security notes

- Requests need `Authorization: Bearer awdm_...` (constant-time check; only a SHA-256 of the token is stored).
- Any request with an `Origin` header is refused, so web pages cannot reach the server through the browser.
- Messages over 4 MB are refused (HTTP 413).
- In desktop local mode other processes on the same computer need a credential: the app's per-launch credential, a
  device token, or this MCP token ([local backend access](local-backend-access.md)). The MCP token is an explicit,
  revocable opt-in for MCP clients, not a boundary against malware running as the same user.

Design notes: [docs/plans/stella-alignment/mcp-server.md](plans/stella-alignment/mcp-server.md).
