<!-- SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->

# i18n contract review corpus (issue #1939)

Synthetic supply agreements in Japanese, German and French, built to extend the
contract fixtures beyond English/Chinese. Each language ships the same four
pieces; the planted defects per language are listed in its expected-notes file
and are the review oracle (a review that misses one, or flags a clean clause,
fails the fixture).

| Language | Clean fixture | Redlined fixture | Checklist | Expected notes |
|---|---|---|---|---|
| ja-JP | `ja-supply.docx` | `ja-supply-redlined.docx` | `ja-checklist.md` | `ja-expected-notes.md` |
| de-DE | `de-supply.docx` | `de-supply-redlined.docx` | `de-checklist.md` | `de-expected-notes.md` |
| fr-FR | `fr-supply.docx` | `fr-supply-redlined.docx` | `fr-checklist.md` | `fr-expected-notes.md` |

How it fits together:

- The **clean fixture** is the agreement as drafted, defects included
  (contradictory payment terms, liability-cap self-contradictions, governing
  law / venue mismatches, defined-term drift, dead cross-references, and for
  French the missing mandatory late-payment mentions of C. com. art. L. 441-10).
- The **redlined fixture** is the same document with the expected review
  applied as tracked changes (`w:ins` / `w:del`) by one native-named reviewer
  per language. Redlines are character/word-level: native punctuation,
  quotation marks and number formats sit in untouched runs.
- Both files are generated from ONE segment source in `generate_corpus.py`
  (stdlib only, deterministic): the clean file is the reject-all view of the
  segments, the redlined file is the marked view. Regenerate with
  `python3 generate_corpus.py`; never edit the .docx binaries directly.
- The **checklist** is the localized Skill checklist for supply agreements in
  that jurisdiction (structure, defined terms, figures/dates, payment terms,
  dispute resolution, liability, confidentiality/IP), written in the language.
- The **expected notes** state, per planted defect: clause, defect, the exact
  expected redline (deletion → insertion) and the checklist basis.

Round-trip verification: the three redlined fixtures were run through the
repo's real-engine revision round-trip guard
(`frontend/tests/lowa-e2e/revision-roundtrip.mjs`, registered temporarily for
the check) — all revisions, authors, dates and accept/reject text parity
survived the LOWA engine unchanged. The clean fixtures load and export
cleanly as zero-revision documents.
