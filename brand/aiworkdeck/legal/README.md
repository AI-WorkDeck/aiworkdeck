<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Legal texts

`<site>/<language>/<name>.md`, for example `cn/zh-CN/terms.md`. Names:

| File | Needed |
|---|---|
| `terms.md`, `privacy.md` | yes, for each site in its main language (`cn`: `zh-CN`, `intl`: `en-US`) |
| `mobile-privacy.md` | no; without it the website has no such page and no link to it |

A visitor whose language has no file gets another language of the same site: Chinese for Traditional Chinese, then
English, then Chinese.

## Format

This is a complete file:

```markdown
# Terms of Service

These terms are an agreement between you and [[company]].

## 1. Who we are

Write to [[support.email]].
```

You may also use:

```markdown
---
eyebrow: Legal
effective: Effective 2026-01-01
summary: One sentence shown under the title instead of the first paragraph
contents: Contents
---

# Terms of Service

First paragraph.

## Read these first {highlights}

- **Bold text** marks what a reader must notice.

## 1. Who we are {#parties}

- a list

> A clause in a coloured box

| Data | Purpose |
| --- | --- |
| Email address | Sign-in |
```

- The lines between the `---` marks are optional: `eyebrow` (small line above the title), `effective`, `summary`,
  `contents` (heading of the table of contents). Without `effective` the page shows the date in `brand.json`.
- `{highlights}` marks the box with the most important points. `{#parties}` sets the link address of a section.
- The privacy text should have a section `{#cross-border}`; the form for new Skills links to it.
- An empty line separates paragraphs. Write `|` in a table cell as `\|`. Other Markdown is shown as plain text.
- Tokens such as `[[brand]]`, `[[company]]` and `[[support.email]]` are replaced.

The texts in this folder belong to AI WorkDeck. Another brand brings its own.
