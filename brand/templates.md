<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# Templates a brand may bring

A template that is absent uses the built-in layout with the brand's name, logo and colours. Every text may contain
brand tokens (`[[brand]]`, `[[company]]`, `[[support.email]]`, ...). `{name}` marks a variable; a template may only use
the variables listed for it.

## Emails: `templates/email/<name>.<lang>.html`

`<lang>` is a language code from `locales.json` (`zh-CN`, `en-US`, ...). The `<title>` of the page is the subject; `validate` refuses a file without one.
The plain-text part is made from the same file. Colours must be inline: mail programs drop style sheets.

| Name | Sent when | Variables | Sent by today |
|---|---|---|---|
| `sign-in-code` | a user signs in with an email address, or confirms a sign-in | `code`, `minutes` | website `lib/mail-auth.ts`, backend `MailAuthService` |
| `password-reset-code` | a user resets the password | `code`, `minutes` | website `lib/mail-auth.ts` |
| `email-binding-code` | a user adds an email address to the account | `code`, `minutes` | backend `MailAuthService` |
| `review-result` | a submitted plugin or pack was reviewed | `item`, `version`, `result`, `reason`, `url` | website `lib/review-notify.ts` |
| `new-comment` | someone comments on a user's post or profile | `title`, `comment`, `url` | website `lib/forum.ts`, `lib/profile-comments.ts` |
| `new-reply` | someone replies to a user's comment | `comment`, `url` | website `lib/forum.ts`, `lib/profile-comments.ts` |
| `badge-awarded` | a user earns a badge | `badge`, `description`, `url` | website `lib/badges.ts` |

Mails that go to our own staff (balance alerts, feature requests, feedback triage) are not templates.

## Documents: `templates/document/<name>`

The blank files behind "new document". Names are fixed:

| Name | Paper and language |
|---|---|
| `blank-a4.docx`, `blank-letter.docx` | English and other languages |
| `blank-a4-zh.docx`, `blank-letter-zh.docx` | Chinese |
| `blank-a4.xlsx`, `blank-letter.xlsx` | all |
| `blank-16x9.pptx` | all |
