<p align="center">
  <a href="https://www.aiworkdeck.com/en">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/banner-en-dark.webp">
      <img src=".github/assets/readme/banner-en-light.webp" alt="AI WorkDeck — The IDE for lawyers. Clear the clutter. Get back to the law." width="100%">
    </picture>
  </a>
</p>

<p align="center">
  Programmers have long had their IDE: files, editing, search, versions and AI in one window.<br>
  <strong>AI WorkDeck brings that infrastructure to legal and document-heavy work</strong> — organised by matter, every conclusion sourced, every AI edit delivered as native Word tracked changes, and drivable from Claude Code, Cursor or Codex over local MCP.
</p>

<p align="center">
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/releases/latest"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-download-en-dark.png"><img src=".github/assets/readme/btn-download-en-light.png" alt="Download for desktop" height="44"></picture></a>&nbsp;
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/stargazers"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-star-en-dark.png"><img src=".github/assets/readme/btn-star-en-light.png" alt="Star on GitHub" height="44"></picture></a>&nbsp;
  <a href="https://www.aiworkdeck.com/web?lang=en"><picture><source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/btn-try-en-dark.png"><img src=".github/assets/readme/btn-try-en-light.png" alt="Try it in your browser" height="44"></picture></a>
</p>

<p align="center">
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/releases/latest"><img src="https://img.shields.io/github/v/release/AI-WorkDeck/aiworkdeck?cacheSeconds=3600" alt="Latest release"></a>
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/stargazers"><img src="https://img.shields.io/github/stars/AI-WorkDeck/aiworkdeck" alt="GitHub stars"></a>
  <a href="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml"><img src="https://github.com/AI-WorkDeck/aiworkdeck/actions/workflows/ci.yml/badge.svg" alt="CI status"></a>
  <a href="legal/LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0--or--later-blue" alt="AGPL-3.0-or-later"></a>
  <br>
  <sub>Free community edition · Windows / macOS · <strong>English</strong> · <a href="README.zh-CN.md">简体中文</a></sub>
</p>

<p align="center">
  <a href="https://www.aiworkdeck.com/api/video?id=promo-en"><img src=".github/assets/readme/hero-en.webp" alt="The real AI WorkDeck interface: case files on the left, a draft complaint in the middle, the AI assistant on the right. Click to watch the 2-minute film." width="100%"></a>
  <br><sub>▶ Click the screenshot to watch the 2-minute film. Real interface; the matter is fictional.</sub>
</p>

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
      <p><strong>AI writes native tracked changes.</strong> Edits are diffed at character granularity inside an embedded LibreOffice WASM editor and written as real <code>w:ins</code> / <code>w:del</code> redlines — never silently overwriting the file.</p>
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
      <p><strong>Extended by Skills, plugins and field capture.</strong> Install sandboxed Web panes, Java tools and Skills in one click — or pair the iOS companion to file site photos and recordings by date. Paid listings earn authors 70% of the sale as Credits (<a href="https://www.aiworkdeck.com/en/legal/terms#marketplace">Terms of Service, section 6</a>).</p>
    </td>
  </tr>
</table>

<sub>All screenshots use fictional demo matters. The interface ships in 20 languages.</sub>

## Use with Claude Code, Cursor, or any MCP client

AI WorkDeck runs a loopback-only [Model Context Protocol](https://modelcontextprotocol.io) server (`http://127.0.0.1:5269/mcp`) so your existing coding or reasoning agent can read a matter and **propose** `.docx` edits without ever touching the file directly.

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset=".github/assets/readme/mcp-flow-dark.svg">
    <img src=".github/assets/readme/mcp-flow-light.svg" alt="Local MCP Document Execution: MCP clients propose structured revisions to AI WorkDeck, which validates unique matches and queues edits for human Accept/Reject as native Word tracked changes." width="100%">
  </picture>
</p>

Enable **Settings → MCP → Local MCP service** in the desktop app, copy the one-time token, and connect in one command:

```bash
claude mcp add --transport http aiworkdeck http://127.0.0.1:5269/mcp --header "Authorization: Bearer awdm_..."
```

Cursor, Codex, and stdio-only clients (Claude Desktop via the bundled zero-dependency bridge) are supported out of the box. Every accepted proposal is signed with the originating client (for example `Claude Code · MCP`) and counted as an AI change in the review panel. Full guide: [MCP server quickstart →](docs/mcp-server.md)

## Video tutorials

Two minutes, one task — 19 short episodes on the [website](https://www.aiworkdeck.com/en/videos). Tutorials are in Chinese for now.

<table>
  <tr>
    <td width="25%" valign="top"><a href="https://www.aiworkdeck.com/en/videos"><img src=".github/assets/readme/tutorial-ep-start-02.webp" alt="Tutorial: With so many AI chat apps, why a workspace?"></a><br><sub>Why a workspace?</sub></td>
    <td width="25%" valign="top"><a href="https://www.aiworkdeck.com/en/videos"><img src=".github/assets/readme/tutorial-ep-lit-04.webp" alt="Tutorial: Linking evidence into the complaint"></a><br><sub>Linking evidence into the complaint</sub></td>
    <td width="25%" valign="top"><a href="https://www.aiworkdeck.com/en/videos"><img src=".github/assets/readme/tutorial-ep-lit-09.webp" alt="Tutorial: Hiding party details before the AI edits a pleading"></a><br><sub>Hiding party details before the AI edits</sub></td>
    <td width="25%" valign="top"><a href="https://www.aiworkdeck.com/en/videos"><img src=".github/assets/readme/tutorial-ep-team-01.webp" alt="Tutorial: Who on the team is busy? See it at a glance"></a><br><sub>Who on the team is busy?</sub></td>
  </tr>
</table>

<a id="quick-start"></a>

## Try it

**Self-contained local demo (no account, no model key).** Starts the workbench on `http://localhost:8080` with a fictional US–Asia supply dispute preloaded: accept/reject AI redlines, click a citation to jump to the source passage, and merge two contract drafts ([walkthrough and screenshots](docs/demo.md)):

```bash
# Prebuilt image (~30 seconds)
docker run --rm -p 127.0.0.1:8080:8080 ghcr.io/ai-workdeck/aiworkdeck-demo:latest

# Or build locally from source (pass DEMO_LANG=zh for the Chinese case)
docker compose -f demo/compose.yml up --build
```

No Docker? `./demo/run.sh` runs the same demo with JDK 21, Maven and Node 20+.

- **Use it:** [macOS / Windows releases](https://github.com/AI-WorkDeck/aiworkdeck/releases/latest) · [try it in the browser](https://www.aiworkdeck.com/web?lang=en) · [website](https://www.aiworkdeck.com/en).
- **Run from source:** [Getting started](docs/getting-started.md) · [Architecture](docs/architecture.md). The contributor stack uses JDK 21, Maven, Node/npm and PostgreSQL; optional sidecars have additional requirements.
- **Read the engineering notes:** [Running LibreOffice WASM in Electron & Character-Level LLM Redlines](docs/engineering/libreoffice-wasm-and-reviewable-redlines.md).
- **Know the data paths:** desktop editing uses local storage by default; cloud models, platform services, hosted add-ins and sync have different data paths. Self-hosting requires configuration and deployment-specific verification. See [Privacy and service data flows](legal/PRIVACY.md).

<a id="what-you-can-inspect-today"></a>

## Build with us

The repository contains the desktop app, workbench, agent backend, document-editor integration and plugin runtime. The foundations map to code you can read:

| Foundation | Where to look |
|---|---|
| Document-native agent edits, character-level tracked changes and checkpoints in embedded LibreOffice WASM | [Engineering deep dive](docs/engineering/libreoffice-wasm-and-reviewable-redlines.md) · [Editor primitives](docs/AI_EDITOR_PRIMITIVES.md) · [Editor bridge](frontend/src/zetaoffice/) |
| Local MCP document execution (`propose_revision`) and zero-dependency stdio bridge | [MCP server quickstart](docs/mcp-server.md) · [stdio bridge](tools/mcp-stdio-bridge/) |
| Source links with anchor-change detection; a pluggable evidence-provider interface | [Evidence contract](docs/EVIDENCE_CONTRACT.md) · [Provider example](examples/hello-evidence-plugin/) |
| Git-backed history, three-way document merge, paragraph-level provenance | [Version engine](backend/src/main/java/com/checkba/version/) |
| Web panes, Java tools, declarative templates and reusable Skills | [Plugin guide](docs/plugin-guide.md) · [SDK](sdk/plugin-sdk/) · [Skill spec](docs/SKILL_SPEC.md) · [Examples](examples/) |
| Built-in workflows and entry points | [Skills](backend/skills/) · [Litigation visualization](litviz/) · [Desktop](desktop/) · [Office/WPS add-in](office-addin/) |

**Build a plugin.** Start with the [minimal web plugin](examples/hello-web-plugin/) (plain HTML and JavaScript, no build step) or the [declarative plugin](examples/hello-declarative-plugin/), or let an agent help you through the [developer walkthrough](docs/plugin-developer-journey.md). Web plugins run in a sandboxed iframe behind a permission-checked bridge; Java plugins run in the backend process and must be trusted. The developer program initially has no application fee; basic profile review is not identity certification, and each plugin version undergoes separate review and signing. The [plugin guide](docs/plugin-guide.md) explains the boundaries and the publication process.

<a id="contributing"></a>

**Contribute.** A small reproducible case is especially valuable: a document that loses formatting, a source link that no longer resolves, an edit that fails to round-trip, or an unclear setup step. Use synthetic or redacted materials, and discuss large changes in an [issue](https://github.com/AI-WorkDeck/aiworkdeck/issues) first. Read the [contribution guide](.github/CONTRIBUTING.md). Code contributions require a one-time [CLA](legal/CLA.md); contributors retain copyright and grant the steward dual-licensing rights. Substantial API changes use the [RFC process](GOVERNANCE.md#rfc-process); the [governance model](GOVERNANCE.md), [maintainers](MAINTAINERS.md), and [contributor directory](https://www.aiworkdeck.com/en/contributors) are public; merged code contributors and published marketplace authors are named there. Plugin and Skill authors can publish through the marketplace ([China](https://www.aiworkdeck.com/zh/plugins) · [International](https://www.workdeck.ai/en/plugins)) under the [marketplace terms](legal/MARKETPLACE-TERMS.md); funded tasks follow the [bounty policy](BOUNTIES.md), with availability and amounts set per issue.

<a id="roadmap"></a>

**Roadmap** — contribution directions, not dated release commitments: reliable document work on complex layouts, long documents, tracked changes and undo; source links that survive edits; a shorter path for builders (clean local demo, self-hosting docs, more examples); and repeatable professional workflows packaged as Skills. Bring a use case to [Discussions](https://github.com/AI-WorkDeck/aiworkdeck/discussions).

## About

AI WorkDeck is an open-source exploration rooted in day-to-day legal work, developed outside working hours with team support and feedback from colleagues. Its initiator, Zewei Han, is a practicing lawyer and a partner at Beijing Redsunny Law. He previously worked at King & Wood Mallesons, where he supported projects of the firm’s legal technology team, and co-authored 《大模型时代的法律科技》 (on legal technology in the era of large models). Contact: [hi@aiworkdeck.com](mailto:hi@aiworkdeck.com).

## Licensing and stewardship

The steward is **北京公富信息技术有限公司 (BEIJING GONG FU INFORMATION TECHNOLOGY LIMITED)**. The same entity operates the domestic and international offerings. Commercial licensing covers the steward's code; third-party components retain their own terms. See [AGPL-3.0-or-later](legal/LICENSE), [commercial licensing](legal/COMMERCIAL-LICENSE.md), [third-party components](legal/THIRD-PARTY-COMPONENTS.md), and [trademarks](legal/TRADEMARKS.md).

<a id="community-fund"></a>

The steward's existing policy allocates **20% of net commercial-licensing revenue** to a community fund for bounties, Skill-creation grants, and community events. This is a public policy that may be adjusted prospectively, not an individual contractual entitlement. Governance roles carry technical authority; economic terms are set separately in the [bounty policy](BOUNTIES.md) and [marketplace terms](legal/MARKETPLACE-TERMS.md).

For licensing needs outside AGPL, contact [hi@aiworkdeck.com](mailto:hi@aiworkdeck.com); the [commercial license](legal/COMMERCIAL-LICENSE.md) sets out the applicable terms.


## Cross-Border Mutual NDA & SAFE Review Skill

### Skill Description

The goal of this bounty is to author a reusable, declarative review skill for reviewing cross-border startup documents, specifically Mutual NDAs and YC-style Post-Money SAFEs. The skill should be able to analyze and highlight redlines in these documents, providing a clear and structured review experience for users.

### Skill Requirements

* The skill should be able to read and parse the contents of Mutual NDAs and YC-style Post-Money SAFEs
* The skill should be able to identify and highlight redlines in the documents, including changes to terms, conditions, and other relevant sections
* The skill should provide a clear and structured review experience for users, including the ability to annotate and comment on specific sections of the document
* The skill should be able to integrate with the AI WorkDeck platform, allowing users to access and review the documents within the platform

### Skill Deliverables

* A fully functional review skill that can be integrated with the AI WorkDeck platform
* A clear and concise documentation of the skill's functionality and usage
* A sample document set that demonstrates the skill's capabilities

### Skill Evaluation Criteria

* The skill's ability to accurately identify and highlight redlines in Mutual NDAs and YC-style Post-Money SAFEs
* The skill's ability to provide a clear and structured review experience for users
* The skill's integration with the AI WorkDeck platform
* The quality and clarity of the documentation and sample document set provided

### Bounty Terms

* The bounty will be awarded upon successful completion of the skill and integration with the AI WorkDeck platform
* The bounty amount is ¥1,500 CNY (or equivalent USD via PayPal / bank transfer)
* The bounty is funded under the [BOUNTIES.md](https://github.com/AI-WorkDeck/aiworkdeck/blob/master/BOUNTIES.md) program.
