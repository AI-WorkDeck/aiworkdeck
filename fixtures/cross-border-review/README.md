<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
# fixtures/cross-border-review — synthetic NDA and SAFE (dev-board#1954)

Fictional parties only, with deliberately planted defects. Not templates, not legal advice; the post-money SAFE is
adapted for testing and is not the Y Combinator form.

| File | Content |
|---|---|
| `mutual-nda-us-prc.docx` | Mutual NDA, New York company x Shenzhen company, English with Chinese parallel clauses |
| `post-money-safe-cayman.docx` | Post-money SAFE for a Cayman issuer described as a Delaware corporation |
| `planted-issues.json` | Every planted issue: file, checklist code of `backend/skills/cross-border-nda-safe-review`, verbatim anchor, defect |

Regenerate (deterministic, byte-identical output): `python3 fixtures/cross-border-review/gen-cross-border-fixtures.py`.
Guarded by `CrossBorderNdaSafeReviewSkillTest`.
