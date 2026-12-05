# Fixtures — nda-safe-review skill (AI WorkDeck bounty issue #1936)

Two clean synthetic `.docx` fixtures. All parties, amounts and dates are fictitious.
Regenerate with `python3 generate-fixtures.py` (requires `python-docx`).

## mutual-nda-synthetic.docx — Mutual NDA (Acme Technologies, Inc. / Bright Future Ltd.)

Planted defects and the checklist item each exercises (see `prompt.md` Step 2):

| # | Clause | Planted defect | Checklist |
|---|--------|----------------|-----------|
| 1 | §2 Confidential Information | Definition has **no exclusions at all** — information already public, independently developed, or rightfully received from a third party is still "Confidential Information" | D — confidentiality carve-outs missing |
| 2 | §3 Residuals | "may use Residuals **for any purpose, including to compete** with the Disclosing Party", with no limitation excluding use of the Confidential Information itself | B — overbroad residuals |
| 3 | §5 Term | Confidentiality obligations survive only **one (1) year** after disclosure — too short for trade-secret-type information | D — survival period |
| 4 | §6 Intellectual Property | "**whether or not using Confidential Information**, are hereby assigned to the Disclosing Party" — swallows the Receiving Party's pre-existing IP and independent work; no reservation schedule | D — overbroad IP assignment |
| 5 | §8 + §9 | Governing law **Delaware**, exclusive venue in the **California** courts | A — law/venue mismatch |

## post-money-safe-synthetic.docx — Post-Money SAFE (Northwind Robotics, Inc. / Meridian Capital)

| # | Clause | Planted defect | Checklist |
|---|--------|----------------|-----------|
| 1 | Recitals + §1 Terms | Valuation Cap **$8,000,000** in the Recitals vs **$10,000,000** in §1 for the same Safe | E — cap arithmetic inconsistency |
| 2 | §3 Most Favored Nation | "automatically be amended to match those more favorable terms, **without cap and without notice**" — no limit to same-kind subsequent SAFEs, no election, no time limit | C — uncapped MFN |
| 3 | §4 Conversion | Converts into Series A Preferred carrying a **2.0x participating liquidation preference** — non-standard; market standard is 1x non-participating | E — liquidation preference interaction |
| 4 | §6 Side Letter (Exhibit B) | Pro-rata right to purchase "**up to 50%** of any future financing, **regardless of the Investor's ownership percentage**" — exceeds any true pro-rata entitlement, no cutback | C — pro-rata trap |
| 5 | §7 + §8 | Governing law **Delaware**, arbitral seat **Singapore (SIAC)** | A — law/venue mismatch |

## Expected review checklist assertions

`NdaSafeReviewSkillTest.java` asserts, for each fixture, that the planted wording is
present in the generated `.docx` (read back with Apache POI `XWPFDocument`) and that
the skill prompt (zh + en) names each of the five checklist areas, so a silent
fixture regeneration that drops a defect fails the test instead of silently passing.
