<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Claude Code、Grok Build（旧 Cursor）、VS Code、Windsurf、Zed、Cline やその他の MCP クライアントから AI WorkDeck を使う

[![AI-WorkDeck/aiworkdeck MCP server](https://glama.ai/mcp/servers/AI-WorkDeck/aiworkdeck/badges/score.svg)](https://glama.ai/mcp/servers/AI-WorkDeck/aiworkdeck)

AI WorkDeck はローカル [MCP](https://modelcontextprotocol.io) サーバーを動かす。オンにすると、自分のコンピュータ上のエージェント（Claude Code、Grok Build（旧 Cursor）、Codex、または任意の MCP クライアント、モデルは Claude、GPT、DeepSeek... 何でも）があなたのプロジェクトを読み、Word 文書への編集を**提案する**。提案はファイルに触れない。あなたは AI WorkDeck でレビューし、承認された提案は文書に変更履歴（`w:ins` / `w:del`）として着地し、クライアント名（例 `Claude Code · MCP`）で署名されるので、文書内で各変更をまだ承認や拒否できる。レビューパネルはこれを AI 変更として数える（AI WorkDeck 自身の隣に）、クライアントラベル付きで、同僚の変更としては決して数えない。

## 1. オンにする

AI WorkDeck デスクトップ → **Settings → MCP → Local MCP service → Turn on**。パネルはトークン（`awdm_...`）とコピー可能なスニペットを表示。トークンは一度だけ表示；再びオンにすると新しいトークンが発行され古いのは使えなくなる。オフにするとエンドポイントが消える。

エンドポイントは `http://127.0.0.1:<port>/mcp`（デスクトップアプリは通常ポート 5269；パネルが正確な URL を表示）。このコンピュータでのみリッスンし、デスクトップ（ローカル）モードでのみ存在する。

## 2. クライアントを接続する

**Claude Code**（パネルからコマンドをコピー）：

```bash
claude mcp add --transport http aiworkdeck http://127.0.0.1:5269/mcp --header "Authorization: Bearer ***"
```

**Grok Build（旧 Cursor）**（`~/.cursor/mcp.json`、パネルにも；設定パスは不変）：

```json
{ "mcpServers": { "aiworkdeck": { "url": "http://127.0.0.1:5269/mcp", "headers": { "Authorization": "Bearer awdm_..." } } } }
```

**Codex**（`~/.codex/config.toml`、パネルにも）。

**Windsurf**（`~/.codeium/windsurf/mcp_config.json`；Cascade の「Open MCP config file」アクションはあなたのビルドが読むファイルを開く、新しいビルドでは `~/.config/devin/mcp_config.json`）。Windsurf は URL フィールドを `serverUrl` と呼ぶ；保存後 Cascade パネルで Refresh をクリック：

```json
{ "mcpServers": { "aiworkdeck": { "serverUrl": "http://127.0.0.1:5269/mcp", "headers": { "Authorization": "Bearer awdm_..." } } } }
```

**Zed**（`~/.config/zed/settings.json`、または Settings → AI → MCP Servers → Add Remote Server）。Zed はキー `context_servers` を使う；`Authorization` ヘッダーを保持せよ、さもないとこのサーバーが提供しない OAuth フローを Zed が始める：

```json
{ "context_servers": { "aiworkdeck": { "url": "http://127.0.0.1:5269/mcp", "headers": { "Authorization": "Bearer awdm_..." } } } }
```

**Cline**（`cline_mcp_settings.json`：Cline パネル → MCP Servers → Configure → Configure MCP Servers；CLI は `~/.cline/data/settings/cline_mcp_settings.json` に保つ）。`type` を明示的に設定せよ、Cline はデフォルトでレガシー SSE トランスポート：

```json
{ "mcpServers": { "aiworkdeck": { "type": "streamableHttp", "url": "http://127.0.0.1:5269/mcp", "headers": { "Authorization": "Bearer awdm_..." } } } }
```

**VS Code**（ワークスペースの `.vscode/mcp.json`）。VS Code はキー `servers` を使い `"type": "http"`：

```json
{ "servers": { "aiworkdeck": { "type": "http", "url": "http://127.0.0.1:5269/mcp", "headers": { "Authorization": "Bearer awdm_..." } } } }
```

下の stdio ブリッジもそこで動く：同じ `servers` キーで `"type": "stdio"`、`command`、`args`、`env`。VS Code から提案された変更は `VS Code · MCP` と署名される。

**stdio しか話さないクライアント**（Claude Desktop など）：パネルは出来上がった `claude_desktop_config.json` スニペットも示す。アプリ自身のランタイムでアプリ内蔵のブリッジを動かすので、Node.js やソースチェックアウトは不要：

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

ソースチェックアウトからは同じ依存ゼロのブリッジを Node 18+ で動ける：同じ二つの `AWD_MCP_*` 変数で `node tools/mcp-stdio-bridge/bridge.mjs`。

同じブリッジは npm に [`@aiworkdeck/mcp-stdio-bridge`](https://www.npmjs.com/package/@aiworkdeck/mcp-stdio-bridge) として公開されている（0.1.1 以降のリリースは npm provenance 証明を運ぶ；`npm audit signatures` で確認）。Node 18+ では `"command": "npx", "args": ["-y", "@aiworkdeck/mcp-stdio-bridge@0.1.2"]` と同じ二つの `AWD_MCP_*` 変数を使う。

ブリッジはループバック URL とだけ話し、`initialize` で受け取ったクライアント名で提案に署名する。

## 3. ツール

| ツール | アクセス | 何をする |
|---|---|---|
| `list_projects` | 読み | 読めるプロジェクト |
| `list_project_files` | 読み | `fileId` 付きのプロジェクトのファイル |
| `read_file` | 読み | ファイルの平文（OCR なし、クラウド呼び出しなし）とその `version` |
| `search_project` | 読み | プロジェクトの全文検索 |
| `propose_revision` | 書き（提案のみ） | `.docx`/`.doc` への編集をレビュー用キュー |

他に `tools/list` が列挙する AI WorkDeck ツール：読み取り専用（メモリ、エビデンス、検索...）とワークベンチデータを変えるが文書テキストは決して変えない四つ（`task_create`、`task_update`、`tag_file`、`create_folder`）。

`propose_revision(fileId, baseVersion, edits[{find, replace, reason}])`：

- `baseVersion` は `read_file` の `version`。その後ファイルが変わっていれば提案は拒否される；再読せよ。
- 各 `find` は文書テキストで**正確に一箇所**に一致しなければならない（編集が適用されるのと同じ順でチェック）。欠落や曖昧な `find` は悪い編集ごとに一行付きで提案全体を拒否、例 `edits[1]: find matches 2 places; include surrounding words so it matches exactly one`。
- `replace` は削除のため空でもよい。提案あたり最大 50 編集；`find` ≤ 2,000 文字、`replace` ≤ 20,000、`reason` ≤ 500；ファイルあたり 20 保留提案。
- プロジェクトへの書き込みアクセスが必要。

## 4. レビュー

保留提案のあるファイルはファイルツリーにバッジを出す。ファイルを開く：エディタ上のバーが各提案を出典と編集付きで列挙する。**Accept** は編集を変更履歴として適用（全部か何もしない；古くなった提案は適用されない）、**Reject** は提案を削除。

署名はクライアントが `initialize` で報告する名前に ` · MCP` を付けたもの。既知のクライアントは友好的な名詞を得る（`claude-code` → `Claude Code`、`vscode-agent-host` → `VS Code`）；他の名前は送られたまま保持、スペースも含む（`Visual Studio Code · MCP`）。字母、数字、`.`、`_`、`-` と単一スペースのみ最大 40 文字保持され、`/` や `(` の後（例バージョン）は破棄。使用可能な名詞のないクライアントは AI WorkDeck として署名。

## セキュリティ注記

- リクエストは `Authorization: Bearer ***` を必要とする（定時間チェック；トークンの SHA-256 のみ保存）。
- `Origin` ヘッダーのあるリクエストは拒否されるので、ウェブページはブラウザ経由でサーバーに届かない。
- 4 MB を超えるメッセージは拒否（HTTP 413）。
- デスクトップローカルモードでは同じコンピュータの他プロセスに資格情報が必要：アプリの起動別資格、デバイスリトークン、またはこの MCP トークン（[local backend access](local-backend-access.md)）。MCP トークンは MCP クライアントへの明示的な、取り消せるオプトインで、同じユーザーとして動くマルウェアに対する境界ではない。

設計注記：[docs/plans/stella-alignment/mcp-server.md](plans/stella-alignment/mcp-server.md)。