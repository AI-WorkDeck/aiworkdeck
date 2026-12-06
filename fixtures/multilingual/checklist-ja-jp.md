# Contract Review Checklist — Japanese (ja-JP)

## Document: nda-ja-jp.docx

Synthetic Japanese Mutual NDA between 株式会社ライジングスター (甲方) and 有限会社テクノビジョン (乙).

### Planted Defects & Expected Review Notes

**D1 — Missing governing law clause (準拠法条項の欠落)**
- Location: No Article on governing law exists in the document.
- Expected redline: `propose_revision` inserting a new Article: `「第10条（準拠法）本契約は、日本国法に準拠し、同法に従って解釈されるものとする。」`
- Severity: Critical — without a choice-of-law clause, courts may apply foreign law to this cross-border agreement.

**D2 — Unenforceable "永遠に" (forever) confidentiality period**
- Location: Article 3, sentence 1.
- Find: `永遠に`
- Replace: `5年間`
- Reason: Japanese courts treat indefinite confidentiality obligations as unenforceable. The industry standard is 3–5 years post-termination.

**D3 — Circular definition of 秘密情報**
- Location: Article 2, definition paragraph.
- Find: `秘密である情報をいう`
- Replace: `開示者の事業に関連する技術上または営業上の情報をいう`
- Reason: Defining "confidential information" as "information that is confidential" is circular and unenforceable. A substantive definition referring to the nature of the information is required.

**D4 — Notice period inconsistency (30 days vs 60 days)**
- Location: Article 5 (30 days) vs Article 8 (60 days).
- Find in Article 8: `60日以内`
- Replace: `30日以内`
- Reason: Article 5 and Article 8 must reference the same notice period. The discrepancy creates ambiguity about the contractual standard.

**D5 — Counterparty name inconsistency (甲方 vs 甲社)**
- Location: Article 7, first sentence.
- Find: `甲社`
- Replace: `甲方`
- Reason: The preamble defines the party as 「甲方」. Using 「甲社」 in Article 7 creates an ambiguity about which entity bears the obligation.

### Character-level redline validation

Each `propose_revision` call must:
- Use `doc_replace_at_anchor` with exact Japanese text as the `find` parameter.
- Not alter adjacent CJK punctuation (「」、。).
- Preserve the full-width space and line structure.
