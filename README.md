<p align="center">
  <a href="https://workdeck.ai/en">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/banner-en-dark.webp">
      <img src=".github/assets/readme/banner-en-light.webp" alt="AI WorkDeck — The IDE for lawyers. Clear the clutter. Get back to the law." width="100%">
    </picture>
  </a>
</p>

<p align="center">
  Programmers have long had their IDE: files, editing, search, versions and AI in one window.<br>
  <strong>AI WorkDeck brings that infrastructure to legal and document-heavy work</strong> — organised by matter, every conclusion sourced, every AI edit delivered as native Word tracked changes, and drivable from Claude Code, Grok Build (formerly Cursor) or Codex over local MCP.
</p>

<p align="center">
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/releases/latest"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-download-en-dark.png"><img src=".github/assets/readme/btn-download-en-light.png" alt="Download for desktop" height="44"></picture></a>&nbsp;
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/stargazers"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-star-en-dark.png"><img src=".github/assets/readme/btn-star-en-light.png" alt="Star on GitHub" height="44"></picture></a>&nbsp;
  <a href="https://workdeck.ai/web?lang=en"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-try-en-dark.png"><img src=".github/assets/readme/btn-try-en-light.png" alt="Try it in your browser" height="44"></picture></a>
</p>

<p align="center">
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/releases/latest"><img src="https://img.shields.io/github/v/release/AI-WorkDeck/aiworkdeck?cacheSeconds=3600" alt="Latest release"></a>
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml"><img src="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml/badge.svg" alt="CI status"></a>
  <a href="legal/LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0--or--later-blue" alt="AGPL-3.0-or-later"></a>
  <br>
  <sub>Free community edition · Windows / macOS · <a href="#try-it">Local demo: automatic sign-in, no model key</a> · <strong>English</strong> · <a href="README.zh-CN.md">简体中文</a></sub>
</p>

<p align="center">
  <a href="https://youtu.be/pr59V43kZFE"><img src=".github/assets/readme/hero-mcp-redline-en.webp" alt="Real captures, no mock-ups: Claude Code proposes edits to a supply agreement over MCP, AI WorkDeck shows the proposal for review, and after Accept the same .docx opens in Microsoft Word with a tracked change signed Claude Code · MCP." width="100%"></a>
  <br><sub>Real captures: Claude Code → AI WorkDeck → Microsoft Word. ▶ <a href="https://youtu.be/pr59V43kZFE">45-second demo</a> · <a href="https://workdeck.ai/api/video?id=promo-en">2-minute film</a>. The matter is fictional.</sub>
</p>

<a id="quickstart"></a>

## Quickstart: Claude Code → Word redlines

1. Install the [desktop app](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest) (macOS / Windows) and open a matter folder with your `.docx` files, or use the fictional supply dispute in [`demo/seed/en`](demo/seed/en).
2. In **Settings → External Tool Connections (MCP)**, click **Turn on** under **Local MCP service** and copy the token (`awdm_...`) right away: it is shown only once, inside the ready-made config blocks.
3. Connect Claude Code:

```bash
claude mcp add aiworkdeck -e AWD_MCP_TOKEN=awdm_... -e AWD_MCP_URL=http://127.0.0.1:5269/mcp -- npx -y @aiworkdeck/mcp-stdio-bridge@0.1.2
```

On Windows, Claude Code may need `cmd /c` in front of `npx` (`-- cmd /c npx -y @aiworkdeck/mcp-stdio-bridge@0.1.2`). You can also paste the Claude Code command shown in Settings.

Timed with v0.95.0 (Windows app, Claude Code on a Mac): the first answer came in about 12 seconds, including the first `npx` download. Then paste a prompt:

| Prompt | What happens |
|---|---|
| `List my AI WorkDeck projects and the Word files in each.` | Reads your matters. Nothing changes. |
| `Search my Supply Dispute project for "liquidated damages" and quote each hit with its file name.` | Searches the whole matter and quotes each hit. |
| `Read 01-Supply-Agreement.docx and summarise the delivery and payment terms in five bullets.` | Reads one document and summarises it. |
| `Read 04-Correspondence.docx and list every deadline or notice period it mentions, with the date and who has to act.` | Pulls dates and duties out of letters. |
| `Compare clauses 3.2 and 8.2 of 01-Supply-Agreement.docx with 02-Amendment-No-1.docx and propose minimal tracked changes in AI WorkDeck, with a reason for each edit.` | Proposes redlines. They wait in AI WorkDeck for your Accept or Reject. |
| `In 01-Supply-Agreement.docx, propose a tracked change that adds one sentence to Article 7 so that confidentiality survives termination for three years.` | Drafts one clause as a tracked insertion. |
| `Check 01-Supply-Agreement.docx for defined terms that are used inconsistently and propose tracked-change fixes, one reason per edit. If there are none, say so and change nothing.` | Proofreads defined terms; changes nothing when they are consistent. |

Every prompt above was run in Claude Code against the demo matter on 0.95.0. The agent only proposes. A proposal shows as a badge on the file and a bar at the top of the open document; the file changes only when you click **Accept and apply as tracked changes**. Word then shows each edit as a tracked change signed `Claude Code · MCP`.

Each proposal is tied to the file version it was made against. After you accept one, an older proposal for the same file shows as **Outdated** and can only be rejected; ask again for a fresh one.

## Why an IDE

**The AI chat box is the command line of the AI era.** A big matter means hundreds of documents, months of work and several people. Lawyers, like programmers, work in text — piles of files, draft after draft, citations to check everywhere. They deserve their own infrastructure too.

| Chat box | AI WorkDeck |
|---|---|
| Start from scratch every time | The context lives with the matter |
| Paste the materials in, one by one | The AI reads the case file and edits the documents |
| Copy the answers back out, piece by piece | Every step leaves a record |

Just a quick question? Switch to chat mode. For the longer argument, read [our thesis →](WHY.md)

## What it does

<table>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/images/demo/1-redline-pending.png" alt="AI edits shown as native Word tracked changes in an English supply agreement, each with Accept and Reject buttons">
      <p><strong>AI writes native tracked changes.</strong> Edits are made inside an embedded LibreOffice WASM editor and written as precise, real <code>w:ins</code> / <code>w:del</code> redlines — never silently overwriting the file.</p>
    </td>
    <td width="50%" valign="top">
      <img src="docs/images/demo/2-evidence-sources.png" alt="Review Sources panel linking conclusions in a breach risk report directly to passages across case documents">
      <p><strong>Every conclusion stays anchored to its source.</strong> Click a citation to land on the supporting passage; modified or orphaned anchors are flagged automatically.</p>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/images/demo/5-merge-compare.png" alt="Git-backed project version timeline on the left and clause-level contract comparison in the editor">
      <p><strong>Git-backed history and document comparison.</strong> Branch an agreement, inspect clause-level differences, and merge versions with paragraph-level provenance instead of <code>Final_v7_FINAL.docx</code>.</p>
    </td>
    <td width="50%" valign="top">
      <img src=".github/assets/readme/feature-market.webp" alt="The in-app marketplace listing Skills, plugins and MCP servers">
      <p><strong>Extended by Skills, plugins and field capture.</strong> Install sandboxed Web panes, Java tools and Skills in one click — or pair the iOS companion to file site photos and recordings by date. Paid listings earn authors 70% of the sale as Credits (<a href="https://workdeck.ai/en/legal/terms#marketplace">Terms of Service, section 6</a>).</p>
    </td>
  </tr>
</table>

<sub>All screenshots use fictional demo matters. The interface ships in 20 languages.</sub>

## How the MCP connection works

AI WorkDeck runs a loopback-only [Model Context Protocol](https://modelcontextprotocol.io) server (`http://127.0.0.1:5269/mcp`). Your agent reads the matter and **proposes** `.docx` edits; it never writes the file itself.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/mcp-flow-dark.svg">
    <img src=".github/assets/readme/mcp-flow-light.svg" alt="Local MCP Document Execution: MCP clients propose structured revisions to AI WorkDeck, which validates unique matches and queues edits for human Accept/Reject as native Word tracked changes." width="100%">
  </picture>
</p>

Clients that speak HTTP can skip the bridge: `claude mcp add --transport http aiworkdeck http://127.0.0.1:5269/mcp --header "Authorization: Bearer awdm_..."`. Grok Build (formerly Cursor), Codex, Windsurf, Zed, Cline and Claude Desktop configs are in the [MCP server guide →](docs/mcp-server.md)

## Video tutorials

Two minutes, one task — 19 short episodes on the [website](https://workdeck.ai/en/videos). Tutorials are in Chinese for now.

<table>
  <tr>
    <td width="25%" valign="top"><a href="https://workdeck.ai/en/videos"><img src=".github/assets/readme/tutorial-ep-start-02.webp" alt="Tutorial: With so many AI chat apps, why a workspace?"></a><br><sub>Why a workspace?</sub></td>
    <td width="25%" valign="top"><a href="https://workdeck.ai/en/videos"><img src=".github/assets/readme/tutorial-ep-lit-04.webp" alt="Tutorial: Linking evidence into the complaint"></a><br><sub>Linking evidence into the complaint</sub></td>
    <td width="25%" valign="top"><a href="https://workdeck.ai/en/videos"><img src=".github/assets/readme/tutorial-ep-lit-09.webp" alt="Tutorial: Hiding party details before the AI edits a pleading"></a><br><sub>Hiding party details before the AI edits</sub></td>
    <td width="25%" valign="top"><a href="https://workdeck.ai/en/videos"><img src=".github/assets/readme/tutorial-ep-team-01.webp" alt="Tutorial: Who on the team is busy? See it at a glance"></a><br><sub>Who on the team is busy?</sub></td>
  </tr>
</table>

<a id="quick-start"></a>

## Try it

**Authenticated local demo (no model key or manual sign-in).** With Docker running, JDK 21, Maven 3, Node 20+, and Chrome/Edge installed, run from a source checkout:

```bash
./scripts/quickstart.sh
```

The command creates an isolated demo account and automatically opens four fictional case documents in a dedicated browser profile. The anonymous Docker demo is retired; existing volumes are preserved. An authenticated Docker entry is planned for 0.95.1. See [getting started](docs/getting-started.md).

- **Use it:** [macOS / Windows releases](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest) · [try it in the browser](https://workdeck.ai/web?lang=en) · [website](https://workdeck.ai/en).
- **Run from source:** [Getting started](docs/getting-started.md) · [Architecture](docs/architecture.md). The contributor stack uses JDK 21, Maven, Node/npm and PostgreSQL; optional sidecars have additional requirements.
- **Read the engineering notes:** [Running LibreOffice WASM in Electron & Precise LLM Redlines](docs/engineering/libreoffice-wasm-and-reviewable-redlines.md).
- **Know the data paths:** desktop editing uses local storage by default; cloud models, platform services, hosted add-ins and sync have different data paths. Self-hosting requires configuration and deployment-specific verification. See [Privacy and service data flows](legal/PRIVACY.md) and the [Security, network egress & tamper-evident archive audit](docs/security-and-network-audit.md).

<a id="own-brand"></a>

### Your own brand on your own servers

Names, logo, colours, company, domains, public keys, legal texts and your own AI skills live in one **brand folder** outside this repo. No code changes, so you keep merging our releases. Works from `v0.100.0`; examples are in [`brand/fixtures/`](brand/fixtures/).

```bash
node brand/tools/new-brand.mjs ~/my-brand --id mybrand --domain example.com --name-zh 产品名 --name-en Name --company-zh 公司全称 --company-en "Company Ltd"
node brand/tools/validate.mjs --draft ~/my-brand      # what is missing and where to get it
node brand/tools/validate.mjs --release ~/my-brand    # must pass before a build
AWD_BRAND_DIR=~/my-brand desktop/scripts/build-app.sh 0.100.0-mybrand.1    # desktop app
```

[`deploy/self-host/awd-host.sh`](deploy/self-host/awd-host.sh) installs the servers; `BRAND_DIR` in its `host.env` names the brand folder. The website and the phone apps are in [aiworkdeck-website](https://github.com/AI-WorkDeck/aiworkdeck-website) and [aiworkdeck-mobile](https://github.com/AI-WorkDeck/aiworkdeck-mobile) and build from the same folder.

Read first what the code cannot tell you: [brand folder reference](brand/README.md), and three handbooks in Chinese: [rebranding](docs/rebranding.zh-CN.md) · [self-hosting](docs/self-hosting.zh-CN.md) · [own skills](docs/own-skills.zh-CN.md).

<a id="what-you-can-inspect-today"></a>

## Build with us

The repository contains the desktop app, workbench, agent backend, document-editor integration and plugin runtime. The foundations map to code you can read:

| Foundation | Where to look |
|---|---|
| Document-native agent edits, precise tracked changes and checkpoints in embedded LibreOffice WASM | [Engineering deep dive](docs/engineering/libreoffice-wasm-and-reviewable-redlines.md) · [Editor primitives](docs/AI_EDITOR_PRIMITIVES.md) · [Editor bridge](frontend/src/zetaoffice/) |
| Local MCP document execution (`propose_revision`) and zero-dependency stdio bridge | [MCP server quickstart](docs/mcp-server.md) · [stdio bridge](tools/mcp-stdio-bridge/) |
| Source links with anchor-change detection; a pluggable evidence-provider interface | [Evidence contract](docs/EVIDENCE_CONTRACT.md) · [Provider example](examples/hello-evidence-plugin/) |
| Git-backed history, three-way document merge, paragraph-level provenance, tamper-evident matter archives | [Version engine](backend/src/main/java/com/checkba/version/) · [CLI verifier](scripts/verify-matter-export.mjs) · [Security & network audit](docs/security-and-network-audit.md) |
| Web panes, Java tools, declarative templates and reusable Skills | [Plugin guide](docs/plugin-guide.md) · [SDK](sdk/plugin-sdk/) · [Skill spec](docs/SKILL_SPEC.md) · [Community Skills (MIT)](https://github.com/AI-WorkDeck/aiworkdeck-skills) · [Examples](examples/) |
| Built-in workflows and entry points | [Skills](backend/skills/) · [Litigation visualization](litviz/) · [Desktop](desktop/) · [Office/WPS add-in](office-addin/) |

**Build a plugin.** Start with the [minimal web plugin](examples/hello-web-plugin/) (plain HTML and JavaScript, no build step; [English quick start](examples/hello-web-plugin/README.en.md)) or the [declarative plugin](examples/hello-declarative-plugin/), or let an agent help you through the [developer walkthrough](docs/plugin-developer-journey.md). Web plugins run in a sandboxed iframe behind a permission-checked bridge; Java plugins run in the backend process and must be trusted. The developer program initially has no application fee; basic profile review is not identity certification, and each plugin version undergoes separate review and signing. The [plugin guide](docs/plugin-guide.md) explains the boundaries and the publication process; the full contract is the [plugin spec](docs/PLUGIN_SPEC.md) (web plugins in [§8](docs/PLUGIN_SPEC.md#8-web-插件v23), host SPI in [§11](docs/PLUGIN_SPEC.md#11-宿主-spiplugin-apiv24)).

<a id="contributing"></a>

**Contribute.** A small reproducible case is especially valuable: a document that loses formatting, a source link that no longer resolves, an edit that fails to round-trip, or an unclear setup step. Use synthetic or redacted materials, and discuss large changes in an [issue](https://github.com/AI-WorkDeck/aiworkdeck/issues) first. Read the [contribution guide](.github/CONTRIBUTING.md). Code contributions require a one-time [CLA](legal/CLA.md); contributors retain copyright and grant the steward dual-licensing rights. Substantial API changes use the [RFC process](GOVERNANCE.md#rfc-process); the [governance model](GOVERNANCE.md), [maintainers](MAINTAINERS.md), and [contributor directory](https://workdeck.ai/en/contributors) are public; merged code contributors and published marketplace authors are named there. Plugin and Skill authors can publish through the marketplace ([China](https://workdeck.ai/zh/plugins) · [International](https://www.workdeck.ai/en/plugins)) under the [marketplace terms](legal/MARKETPLACE-TERMS.md); funded tasks follow the [bounty policy](BOUNTIES.md), with availability and amounts set per issue.

<a id="roadmap"></a>

**Roadmap** — contribution directions, not dated release commitments: reliable document work on complex layouts, long documents, tracked changes and undo; source links that survive edits; a shorter path for builders (clean local demo, self-hosting docs, more examples); and repeatable professional workflows packaged as Skills. Bring a use case to [Discussions](https://github.com/AI-WorkDeck/aiworkdeck/discussions).

## About

AI WorkDeck is an open-source exploration rooted in day-to-day legal work, developed outside working hours with team support and feedback from colleagues. Its initiator, Zewei Han, is a practicing lawyer and a partner at Beijing Redsunny Law. He previously worked at King & Wood, where he supported projects of the firm’s legal technology team, and co-authored 《大模型时代的法律科技》 (on legal technology in the era of large models). Contact: [hi@aiworkdeck.com](mailto:hi@aiworkdeck.com).

## Licensing and stewardship

The steward is **北京公富信息技术有限公司 (BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED)**. The same entity operates the domestic and international offerings. Commercial licensing covers the steward's code; third-party components retain their own terms. See [AGPL-3.0-or-later](legal/LICENSE), [commercial licensing](legal/COMMERCIAL-LICENSE.md), [third-party components](legal/THIRD-PARTY-COMPONENTS.md), and [trademarks](legal/TRADEMARKS.md).

<a id="community-fund"></a>

The steward's existing policy allocates **20% of net commercial-licensing revenue** to a community fund for bounties, Skill-creation grants, and community events. This is a public policy that may be adjusted prospectively, not an individual contractual entitlement. Governance roles carry technical authority; economic terms are set separately in the [bounty policy](BOUNTIES.md) and [marketplace terms](legal/MARKETPLACE-TERMS.md).

For licensing needs outside AGPL, contact [hi@aiworkdeck.com](mailto:hi@aiworkdeck.com); the [commercial license](legal/COMMERCIAL-LICENSE.md) sets out the applicable terms.
