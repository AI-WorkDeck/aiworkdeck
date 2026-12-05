# Contract Review Checklist — German (de-DE)

## Document: supply-de-de.docx

Synthetic German supply contract (Liefervertrag) between MechaProdukte GmbH (Lieferant) and TechBau AG (Besteller).

### Planted Defects & Expected Review Notes

**D1 — Lieferfrist-Inkonsistenz (§ 3 vs § 7)**
- Location: § 3 Lieferung and § 7 Lieferfrist (Rücktrittsrecht).
- § 3 states: `14 Tagen`; § 7 states: `21 Tage`.
- Find in § 7: `21 Tage`
- Replace: `14 Tage`
- Reason: Both clauses regulate the delivery period. The inconsistency creates contractual ambiguity and may undermine the Rücktrittsrecht (right of withdrawal). Align both to 14 Tage (the stricter standard from § 3).

**D2 — Gerichtsstandsklausel (jurisdiction) incompatible with governing law**
- Location: § 8 Anwendbares Recht und Gerichtsstand.
- The contract nominates German law (`deutsches Recht`) but specifies `Handelsgericht Wien` (Austria) as the exclusive jurisdiction.
- Find: `Handelsgericht Wien`
- Replace: `Landgericht Berlin`
- Reason: A German-law contract subject to Austrian jurisdiction creates enforcement complications. Under the EU Brussels I bis Regulation, the clause is valid but commercially inadvisable. For German-law governed B2B contracts, a German court (here Berlin, where the Lieferant is based) is the standard choice.

**D3 — Gewährleistungsfrist below BGB § 438 Mindestfrist**
- Location: § 5 Gewährleistung.
- Find: `6 Monate`
- Replace: `2 Jahre`
- Reason: Under BGB § 438 Abs. 1 Nr. 3, the statutory warranty period for goods (Kaufvertrag) is 2 Jahre. Shortening it to 6 months is permissible only in specific B2B contexts and must comply with § 475 BGB. The current clause makes no such qualification and is likely void under § 309 Nr. 8b BGB.

**D4 — Vertragsstrafe without cap (§ 343 BGB)**
- Location: § 6 Vertragsstrafe.
- Current text: 0.5 % per working day, no cap.
- Insert after the penalty clause: `Die Vertragsstrafe ist auf insgesamt 5 % des Nettokaufpreises begrenzt.`
- Reason: German courts (BGH) regularly reduce disproportionate penalties under § 343 BGB. Without a cap, the clause is commercially risky and may be invalidated entirely.

### Character-level redline validation

Each `propose_revision` call must:
- Preserve German legal abbreviations (BGB, HGB, GmbH, AG) exactly.
- Not alter German number formatting (EUR 85.000,00 uses period as thousands separator and comma as decimal).
- Preserve typographic details: § symbol, Abs., Nr. punctuation.
