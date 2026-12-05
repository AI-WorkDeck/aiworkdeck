<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Zotero / BibTeX Reference Connector

A sandboxed Web plugin for AI WorkDeck that reads local `.bib` / `.bibtex` and Zotero CSL-JSON (`.csl.json` / `.json`) bibliography exports inside the current project, searches references by author, title, year, or citation key, and inserts formatted citations directly into an open `.docx` draft.

[中文文档](README.md)

## Features

- **Strict Sandbox & Zero Telemetry**: Declares only `file_read` and `editor` permissions (no `network` permission and zero outbound requests), communicating exclusively over `awd-plugin-sdk.js`.
- **Resilient BibTeX & Zotero CSL-JSON Parsing (`web/parser.js`)**:
  - State-machine BibTeX parser handling `@string` macros, `#` concatenation, nested `{...}` / `"..."` delimiters, LaTeX diacritics (`{\"u}`, `\'e`, `\v{c}`), corporate authors (`{World Health Organization}`), name particles/suffixes, BibLaTeX `date`, and graceful malformed-entry recovery.
  - Zotero CSL-JSON parser supporting top-level arrays and `{ items: [...] }` exports, numeric/string `issued.date-parts` and `literal` dates, while ignoring unrelated config JSON files.
- **Five Citation Styles (`web/formatter.js`)**: APA 7th, Chicago Author-Date, IEEE, Bluebook (including legal cases/legislation), and GB/T 7714, with optional page/section locators and multi-select batch insertion.
- **Host-Native Theme & Bilingual Support**: Built strictly with `.awd-*` SDK classes and `--awd-*` CSS tokens with fallbacks for light/dark themes, plus `l10n/en-US.json` and `l10n/zh-CN.json`.

## Local Validation & Tests

From the repository root:

```bash
node --test examples/zotero-bibtex-connector/tests/connector.test.mjs
node scripts/plugin-dev.mjs validate examples/zotero-bibtex-connector
node scripts/check-spdx.mjs
```
