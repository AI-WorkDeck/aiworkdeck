# Contract Review Checklist — French (fr-FR)

## Document: nda-fr-fr.docx

Synthetic French NDA (Accord de Non-Divulgation) between InnovateTech SAS (Divulgateur) and ConseilPro SARL (Récepteur).

### Planted Defects & Expected Review Notes

**D1 — Incohérence de la durée de confidentialité (Article 3 vs Article 7)**
- Location: Article 3 (3 ans) vs Article 7 (5 ans).
- Find in Article 7: `5 ans`
- Replace: `3 ans`
- Reason: The post-termination confidentiality obligation must be consistent throughout the agreement. Article 3 sets 3 years; Article 7 sets 5 years. Under French law (C. civ. art. 1162), the more restrictive interpretation would apply, but the inconsistency creates litigation risk.

**D2 — Clause de non-sollicitation sans étendue géographique**
- Location: Article 4 Non-sollicitation.
- Current text: no geographic scope stated.
- Insert before the period: `, sur le territoire de l'Union européenne`
- Reason: Under French law and GDPR-influenced judicial practice, unlimited geographic scope for non-solicitation clauses is increasingly struck down. French courts require a geographic limitation to maintain proportionality under C. trav. art. L. 1221-1.

**D3 — Communications orales sans confirmation écrite (Art. 2)**
- Location: Article 2, definition of Informations Confidentielles.
- Find: `qu'ils soient communiqués par écrit ou oralement`
- Replace: `communiqués par écrit, ou oralement sous réserve d'une confirmation écrite dans les 15 jours suivant la divulgation`
- Reason: French courts (Cour de cassation, Com. 11 juil. 2006) have held that oral disclosures must be followed by written confirmation to be enforceable as confidential under a NDA. The current formulation exposes the Divulgateur to challenges on enforceability.

**D4 — Pénalités de retard référençant le «taux légal en vigueur» sans précision**
- Location: Article 5 Pénalités de retard.
- Find: `taux légal en vigueur`
- Replace: `taux d'intérêt légal applicable aux créances entre professionnels, majoré de 10 points, conformément à l'article L. 441-10 du Code de commerce`
- Reason: The «taux légal» changes annually (arrêté of the Minister of Justice). Citing it without a specific statutory reference or fallback rate creates uncertainty. For B2B contracts, the statutory late-payment penalty under C. com. art. L. 441-10 should be referenced explicitly.

**D5 — Droit applicable (France) incompatible avec le tribunal compétent (Genève)**
- Location: Article 8 Droit applicable et juridiction compétente.
- Find: `Tribunal de Commerce de Genève`
- Replace: `Tribunal de Commerce de Paris`
- Reason: Choosing French law but submitting disputes to a Swiss tribunal creates complications under the Lugano Convention and may require re-pleading French law as foreign law in Swiss proceedings. For a France-based counterparty agreement, the Tribunal de Commerce de Paris is the standard choice.

### Character-level redline validation

Each `propose_revision` call must:
- Preserve French typographic conventions: «guillemets», accented characters (é, è, ê, â, î, ô, ù), ligatures (œ), and no-break spaces before `:` and `?`.
- Preserve legal citation formatting (C. civ., C. trav., C. com., art., al.).
- Not alter SAS/SARL corporate designations.
