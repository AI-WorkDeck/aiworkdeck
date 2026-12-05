# zotero-bibtex-web-plugin

中文：[README.md](./README.md)

Sample sandboxed web plugin: pick a BibTeX (`.bib`) file or a Zotero CSL-JSON export (`.json`)
from the current project, search it by author, year or title, and insert a formatted citation at
the cursor of the open Word document. No Java, no build step. It is a sample under `examples/`
only: it is not in the marketplace or the official plugin set.

```
zotero-bibtex-web-plugin/
├── manifest.json          frontendEntry web/index.html; permissions file_read + editor (no network)
├── l10n/                  en-US.json, zh-CN.json: every UI and manifest string (source of truth)
├── web/
│   ├── index.html         markup only, no literal text
│   ├── panel.js           wiring to the host bridge (awd.*)
│   ├── citations.js       pure parser / search / formatter (CitationKit)
│   ├── i18n.js            host language -> string table
│   ├── l10n.js            generated mirror of l10n/*.json (the sandbox CSP blocks fetch)
│   └── awd-plugin-sdk.js  SDK copy (byte-identical to sdk/plugin-sdk/)
├── scripts/build-l10n.mjs regenerates web/l10n.js
└── tests/                 offline node:test suites + fixtures
```

## Use it

1. Export your Zotero library (or a collection) into the project: **File > Export Library...**,
   format **BibTeX** or **CSL JSON**. Any project `.bib` works too.
2. Copy the plugin into the plugins folder (`backend/plugins/` in development,
   `~/.aiworkdeck/plugins/` in the desktop app) and rescan in the Plugin Marketplace:
   `cp -R examples/zotero-bibtex-web-plugin backend/plugins/`
3. Open a Word document, open the panel, choose the library file, search, click **Insert**. The
   text goes in through `awd.doc.insertText` as a tracked change signed AI WorkDeck.

Search: plain terms match author names, title words or an exact year, and every term must match
(`smith 2020`). Prefixes restrict a term: `author:smith`, `year:202` (prefix), `title:contract`.
Matching ignores case and accents (`muller` finds Müller).

Styles: in-text `(Warren & Brandeis, 1890)`, APA 7 reference, Chicago author-date reference.
They are deliberately small, plain-text approximations for a sample, not a full CSL engine.

## Host APIs used

`awd.ready`, `awd.files.list` / `awd.files.read` (`file_read`), `awd.doc.insertText` (`editor`),
`awd.storage.get/set` (last library and style), `awd.events.on('files.changed')`. Errors such as
`no_active_document`, `permission_denied` and `unknown_method` are shown as readable messages.

## Theme and languages

The CSS uses only the host's `--awd-*` tokens (pushed by the SDK for light and dark) and the SDK's
`awd-*` component classes, so there is no colour in the plugin. Every user-visible string is a key
in `l10n/<locale>.json`; the panel follows the host language (`zh-*` -> zh-CN, others -> en-US).
After editing a string run `node examples/zotero-bibtex-web-plugin/scripts/build-l10n.mjs`.

## Tests

```bash
node --test examples/zotero-bibtex-web-plugin/tests/*.test.mjs
```

All offline. `citations.test.mjs` covers BibTeX (macros, `#`, accents, `von` particles, braced
corporate authors, malformed entries), CSL-JSON, search and the three styles. `l10n.test.mjs`
checks key and placeholder parity, the generated mirror, no literal text in the markup and no
colour literals. `panel.test.mjs` loads the real page in JSDOM with a stub host bridge (it needs
`frontend/node_modules`, i.e. `npm ci` in `frontend/`). CI runs them in the frontend job.
