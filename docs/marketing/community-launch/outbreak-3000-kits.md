<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# AI WorkDeck 90-Day Open-Source Distribution & Bounty Kit (195 → 3,000+ Stars)

- **Origin**: Approved 2026-12-04 (`dev-board#1952`, aligned with `dev-board#1938` 90-Day Directive).
- **Editorial standard**: Calm, architectural, verifiable, zero hype, zero emojis, zero superlatives ("best", "revolutionary", "game-changer"). Every claim maps to code, benchmarks, or reproducible demos in this repository.
- **Hard redlines**: Organic growth only. Never buy stars, exchange stars, or spam identical copy across communities.

---

## Pre-Launch Gate (Verify Before Firing Wave 1)

1. Merge the Phase 0 PR (GHCR demo workflow + upgraded READMEs + engineering essay + npm-ready bridge) and verify `ghcr.io/ai-workdeck/aiworkdeck-demo:latest` is **public** on GHCR (`docker run --rm -p 127.0.0.1:8080:8080 ghcr.io/ai-workdeck/aiworkdeck-demo:latest` starts cleanly).
2. Publish `@aiworkdeck/mcp-stdio-bridge@0.1.0` to npm:
   ```bash
   cd tools/mcp-stdio-bridge && npm login && npm publish --access public
   ```
3. Verify HN account health before submitting either HN strike (do **not** submit from a shadow-dead account; confirm `hanzewei_asa` appeal status first).
4. Record the 45-second English MCP demo clip (shot list below) on clean desktop v0.93.0+ with the fictional US–Asia supply agreement.

---

## Wave 1: MCP + Claude Code / Cursor Ecosystem (Weeks 2–3)

### 1.1 45-Second Flagship Demo Video Shot List (English UI, 16:9, 1440p, 60fps)

- **0:00–0:06** Split screen: left terminal running Claude Code; right window showing AI WorkDeck (`01-Supply-Agreement.docx`, clean ivory light theme). Minimal serif lower-third: *"Claude Code proposes Word redlines over local MCP."*
- **0:06–0:18** In Claude Code: prompt *"Review Clause 3.2 and 5.1 against Amendment No. 1 and propose tracked changes to the supply agreement."* Terminal calls `read_file` → `propose_revision`.
- **0:18–0:28** AI WorkDeck file tree shows the pending proposal badge; proposal banner opens at the top of the editor showing author `Claude Code · MCP` and exact diffs. Click **Accept**.
- **0:28–0:38** Document renders character-level `w:ins` / `w:del` tracked changes (`March 15` → `March 31`). Click **Accept** on one change, **Reject** on another.
- **0:38–0:45** Open the saved `.docx` in Microsoft Word — formatting and tracked changes appear intact. End card: `github.com/AI-WorkDeck/aiworkdeck` · `AGPL-3.0`.

### 1.2 MCP Directory Submissions (Smithery / Glama / PulseMCP / MCP.so / `awesome-mcp-servers`)

- **Name**: `AI WorkDeck Local MCP Server`
- **One-liner**: `Local-first MCP server that lets Claude Code, Cursor, and Claude Desktop read project files and propose reviewable Word (.docx) tracked changes (w:ins / w:del) without overwriting the file.`
- **Repo / Docs**: `https://github.com/AI-WorkDeck/aiworkdeck/blob/master/docs/mcp-server.md`
- **Transport**: Streamable HTTP (`http://127.0.0.1:5269/mcp`) + zero-dependency stdio bridge (`npx -y @aiworkdeck/mcp-stdio-bridge`)
- **Key Tools**: `list_projects`, `list_project_files`, `read_file`, `search_project`, `propose_revision`

### 1.3 Reddit Native Post (`r/ClaudeAI` or `r/cursor` — pick one per week)

**Title**: `I built a local MCP server so Claude Code can propose real Word (.docx) tracked changes instead of overwriting files`

**Body**:
```text
One recurring gap when using Claude Code or Cursor on contracts, specs, or papers is the last mile into Word (.docx). Rewriting XML on disk destroys formatting or skips tracked changes, and copying Markdown back into Word loses reviewability.

We just shipped a loopback-only MCP server inside AI WorkDeck (open-source, AGPL-3.0, embedded LibreOffice compiled to WebAssembly) with a single write primitive designed to stay safe:

  propose_revision(fileId, baseVersion, edits: [{ find, replace, reason }])

How it works:
- It never touches the file directly. It validates baseVersion and verifies upfront that every `find` string matches exactly one location in order.
- Accepted proposals are diffed at character granularity (Myers diff with atomic numeric tokens so `70% -> 30%` doesn't render as `730%`) and applied as native `w:ins` / `w:del` tracked changes signed with the client name (e.g. `Claude Code · MCP`).
- Works over local HTTP (`claude mcp add --transport http aiworkdeck http://127.0.0.1:5269/mcp ...`) or via a zero-dependency stdio bridge for Claude Desktop.

Docs & security model: https://github.com/AI-WorkDeck/aiworkdeck/blob/master/docs/mcp-server.md
30-second local Docker demo (no account, no key):
  docker run --rm -p 127.0.0.1:8080:8080 ghcr.io/ai-workdeck/aiworkdeck-demo:latest

Curious how others are handling reviewable Office/Word edits from coding agents.
```

### 1.4 X (Twitter) Thread (Editorial, Calm, Video-First)

- **Post 1 (attach 45s demo video, no link in first post)**:
  > Programmers have diffs, branches, and code review. People who ship Word documents are still pasting chat output into `Final_v7_FINAL.docx`.
  >
  > We added a local MCP server to AI WorkDeck so Claude Code, Cursor, and Codex can propose real character-level Word tracked changes — never silently overwriting a file.
- **Post 2**:
  > The write tool is deliberately proposal-only: `propose_revision(fileId, baseVersion, edits[])`.
  >
  > If the file changed since the agent read it, or any `find` string is ambiguous, the whole batch is rejected upfront. When you click Accept, edits land as native `w:ins` / `w:del` signed `Claude Code · MCP`.
- **Post 3**:
  > Under the hood, the editor is LibreOffice 24.2.8 compiled to WebAssembly running inside Electron.
  >
  > Getting it reliable took solving a 40% Embind stack-trace CPU tax, a 1 GB WASM heap ceiling, Retina-to-1x monitor clipping, and why naive character diffing turns `70% -> 30%` into `730%`.
- **Post 4 (links)**:
  > Everything is open source (AGPL-3.0).
  >
  > Repo: https://github.com/AI-WorkDeck/aiworkdeck
  > Engineering write-up: https://github.com/AI-WorkDeck/aiworkdeck/blob/master/docs/engineering/libreoffice-wasm-and-reviewable-redlines.md
  > 30s local Docker demo (no account, no API key):
  > `docker run --rm -p 127.0.0.1:8080:8080 ghcr.io/ai-workdeck/aiworkdeck-demo:latest`

---

## Wave 2: Hacker News Double-Strike & Chinese OSS Curators (Weeks 3–6)

### 2.1 Hacker News Strike A — Engineering Deep Dive (Week 3, Tue–Thu 08:00–09:00 US Eastern)

- **URL**: `https://github.com/AI-WorkDeck/aiworkdeck/blob/master/docs/engineering/libreoffice-wasm-and-reviewable-redlines.md`
- **Title** (77 chars): `Running LibreOffice WASM in Electron and turning LLM edits into Word redlines`
- **First comment (from author, calm & technical)**:
  ```text
  Author here. I'm a practicing lawyer who started building an open-source workspace for document-heavy matters because chat boxes break down the moment you have 100 files, citations, and real `.docx` tracked changes.

  Embedding LibreOffice compiled to WebAssembly (building on Allotropia's zetaoffice branch) solved `.docx` round-trip fidelity, but surfaced a very specific set of systems problems: Embind ASSERTIONS burning ~40% CPU on stack traces, hitting the 1 GB WASM heap ceiling after ~30 autosaves, Qt WASM vs. LibreOffice DPR divergence across monitors, and why `70% -> 30%` breaks naive character diffs.

  Every benchmark and regression test mentioned in the write-up is in the repo. Happy to answer questions about the WASM/UNO bridge, the OOXML `w:date` quirks, or the local MCP proposal gate.
  ```

### 2.2 Hacker News Strike B — Show HN (Week 6, 3 weeks after Strike A)

- **URL**: `https://github.com/AI-WorkDeck/aiworkdeck`
- **Title** (77 chars): `Show HN: AI WorkDeck – Local IDE for .docx with reviewable AI redlines & MCP`
- **Comment**: Lead with the 30-second Docker demo (`docker run --rm -p 127.0.0.1:8080:8080 ghcr.io/ai-workdeck/aiworkdeck-demo:latest`), the `propose_revision` MCP gate for Claude Code / Cursor, and local-first storage by default.

### 2.3 Chinese OSS Curators & Tech Media (Weeks 4–6)

**阮一峰《科技爱好者周刊》/ HelloGitHub 更新自荐（附新动图/英文演示图 + 30 秒 Docker Demo）**：
```text
**AI WorkDeck（v0.93 更新）**：面向法律与专业文档工作的开源桌面 IDE（AGPL-3.0）。

近期完成了三项面向开发者的核心升级：
1. **本机 MCP 文档执行服务**：支持 Claude Code、Cursor、Codex、Claude Desktop 通过 `propose_revision` 对真实 `.docx` 提交修改提案，人工接受后落为字符级原生 Word 修订（`w:ins` / `w:del`），绝不静默覆盖原稿；
2. **内嵌 LibreOffice WASM 引擎深度优化**：解决 Embind 堆栈损耗（CPU 降 ~40%）、1 GB 堆无痛热换引擎与数字整词 Myers 修订算法，附完整中英工程复盘；
3. **30 秒本地 Docker 演示**（无需账号、无需模型 Key）：`docker run --rm -p 127.0.0.1:8080:8080 -e DEMO_LANG=zh ghcr.io/ai-workdeck/aiworkdeck-demo:latest`。

仓库：https://github.com/AI-WorkDeck/aiworkdeck
工程实战长文：https://github.com/AI-WorkDeck/aiworkdeck/blob/master/docs/engineering/libreoffice-wasm-and-reviewable-redlines.zh-CN.md
```

**掘金 / 知乎 / 开源中国 / 机器之心 / 量子位投稿标题建议**：
- 技术深文直接首发 [libreoffice-wasm-and-reviewable-redlines.zh-CN.md](../../engineering/libreoffice-wasm-and-reviewable-redlines.zh-CN.md)（标题：《把 LibreOffice WASM 塞进 Electron，让 Claude Code 写出字符级 Word 修订：我们踩过的 8 个硬核工程坑》）。

---

## Wave 3: Awesome Lists & Newsletter Curators (Weeks 2–8)

### 3.1 Pending & Ready Awesome-List Actions

1. Verify `zeweihan` external PR creation permission with a single real PR to `awesome-selfhosted/awesome-selfhosted-data` (4-month age gate passed since 2026-09-17; branch `zeweihan:add-ai-workdeck` already prepared).
2. Submit `sindresorhus/awesome-electron` (`zeweihan:add-ai-workdeck`, >100★ gate passed at 195★):
   ```bash
   gh pr create --repo sindresorhus/awesome-electron --head zeweihan:add-ai-workdeck \
     --title "Add AI WorkDeck" --body-file docs/marketing/community-launch/awesome-electron-pr-body.md
   ```
3. Submit `punkpeye/awesome-mcp-servers` and `modelcontextprotocol/servers` (Community Servers section) highlighting `propose_revision` for `.docx` tracked changes.
4. Submit to **OpenAlternative.co**, **AlternativeTo**, and **Selfh.st**.

### 3.2 Curator / Newsletter Pitch (5-Line Editorial Email — Console.dev, TLDR Open Source, Ben's Bites, Changelog)

```text
Subject: Open-source local IDE for .docx: LibreOffice WASM + MCP tracked changes

Hi {Name},

Sharing a project your readers in {newsletter} might find unusual: AI WorkDeck (AGPL-3.0) embeds LibreOffice compiled to WebAssembly inside Electron so AI agents — including Claude Code and Cursor via a local MCP server — can propose character-level Word tracked changes without ever silently overwriting a `.docx`.

Two things that might be worth featuring:
- A 30-second self-contained Docker demo (no account or API key): `docker run --rm -p 127.0.0.1:8080:8080 ghcr.io/ai-workdeck/aiworkdeck-demo:latest`
- Our technical post-mortem on Embind CPU overhead, 1 GB WASM heap recycling, and Myers numeric-token redlining: https://github.com/AI-WorkDeck/aiworkdeck/blob/master/docs/engineering/libreoffice-wasm-and-reviewable-redlines.md

Repo: https://github.com/AI-WorkDeck/aiworkdeck

Best,
Zewei
```

---

## Wave 4: First-Batch Paid Community Bounties (6 Specs, Total Cap ¥11,000)

Aligned with [BOUNTIES.md](../../../BOUNTIES.md) (funded from the published 20% Community Fund policy; paid strictly upon PR merge + CLA):

| # | Issue Title | Scope & Acceptance Bar | Tier / Bounty |
|---|---|---|---:|
| B1 | `Bounty: CourtListener / SEC EDGAR Evidence Provider Plugin` | Working `EvidenceProvider` plugin following `examples/hello-evidence-plugin/` that resolves public US case citations or SEC filings into clickable source anchors with unit tests. | Major · ¥3,000 |
| B2 | `Bounty: Zotero / BibTeX Reference Connector Plugin` | Sandboxed web plugin reading a local BibTeX / Zotero export and inserting linked citations into open `.docx` drafts with regression tests. | Standard · ¥2,000 |
| B3 | `Bounty: Cross-Border Mutual NDA & SAFE Review Skill (EN/ZH)` | Declarative Skill (`docs/SKILL_SPEC.md`) with structured clause checklist, redline guidance, and synthetic test fixture. | Standard · ¥1,500 |
| B4 | `Bounty: Complex DOCX Redline Round-Trip Fixtures (Nested Tables & Footnotes)` | 4 synthetic `.docx` fixtures covering nested tables, footnotes, headers/footers, and mixed CJK/Latin tracked changes integrated into `npm run test:lowa-revision-roundtrip`. | Standard · ¥1,500 |
| B5 | `Bounty: Multilingual Contract Review Skill Corpus (JA / DE / FR)` | Synthetic contract fixtures + localized review Skill demonstrating 20-language workbench parity. | Standard · ¥1,500 |
| B6 | `Bounty: MCP Client Integration Guides & Smoke Tests (Zed, Windsurf, Cline)` | Tested config snippets and stdio-bridge smoke assertions for 3 additional MCP clients in `docs/mcp-server.md`. | Standard · ¥1,500 |
