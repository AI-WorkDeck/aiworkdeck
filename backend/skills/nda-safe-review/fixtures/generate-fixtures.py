# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later

"""Regenerate the synthetic fixtures for the nda-safe-review skill.

Usage:  python3 generate-fixtures.py
Output: mutual-nda-synthetic.docx, post-money-safe-synthetic.docx (same directory)

All parties, amounts and dates are fictitious. Each fixture plants exactly the
defects listed in README.md next to it; the expected review checklist assertions
live in NdaSafeReviewSkillTest.java. The documents themselves read like real
instruments — the planted defects are realistic wording, not annotations.
"""

from docx import Document
from docx.shared import Pt


def base_doc(title: str) -> Document:
    doc = Document()
    style = doc.styles["Normal"]
    style.font.name = "Calibri"
    style.font.size = Pt(11)
    note = doc.add_paragraph(
        "Synthetic test fixture — all parties, amounts and dates are fictitious. "
        "For testing the nda-safe-review skill only."
    )
    note.runs[0].italic = True
    doc.add_heading(title, level=0)
    return doc


def clause(doc: Document, number: str, heading: str, text: str) -> None:
    p = doc.add_paragraph()
    run = p.add_run(f"{number}. {heading}. ")
    run.bold = True
    p.add_run(text)


def build_nda() -> None:
    doc = base_doc("MUTUAL NON-DISCLOSURE AGREEMENT")
    doc.add_paragraph(
        "This Mutual Non-Disclosure Agreement (this \"Agreement\") is entered into as of "
        "1 March 2026 (the \"Effective Date\"), by and between Acme Technologies, Inc., "
        "a Delaware corporation (\"Acme\"), and Bright Future Ltd., a Singapore company "
        "(\"Bright Future\"). Each of Acme and Bright Future is a \"Party\" and collectively "
        "the \"Parties\"."
    )
    clause(
        doc, "1", "Purpose",
        "The Parties wish to explore a potential commercial partnership under which each "
        "Party may disclose Confidential Information to the other (the \"Purpose\").",
    )
    clause(
        doc, "2", "Confidential Information",
        "\"Confidential Information\" means all information disclosed by a Party "
        "(the \"Disclosing Party\") to the other Party (the \"Receiving Party\") in "
        "connection with the Purpose, in any form, that is marked confidential or that "
        "a reasonable person would understand to be confidential.",
    )
    clause(
        doc, "3", "Residuals",
        "Notwithstanding anything to the contrary, the Receiving Party may use Residuals "
        "for any purpose, including to compete with the Disclosing Party. \"Residuals\" "
        "means general knowledge, skills and experience retained in the unaided memory "
        "of the Receiving Party's personnel.",
    )
    clause(
        doc, "4", "Obligations",
        "The Receiving Party shall hold all Confidential Information in strict confidence, "
        "shall not disclose it to any third party except its employees and advisors who "
        "need to know, and shall protect it with at least the same care it uses for its "
        "own confidential information.",
    )
    clause(
        doc, "5", "Term",
        "This Agreement takes effect on the Effective Date and continues for two (2) years. "
        "The Receiving Party's confidentiality obligations survive for one (1) year after "
        "the disclosure of the relevant Confidential Information.",
    )
    clause(
        doc, "6", "Intellectual Property",
        "All inventions, works and developments conceived by the Receiving Party during "
        "the Term, whether or not using Confidential Information, are hereby assigned to "
        "the Disclosing Party.",
    )
    clause(
        doc, "7", "No Other Obligations",
        "Nothing in this Agreement obliges either Party to enter into any further agreement "
        "or to disclose any particular information.",
    )
    clause(
        doc, "8", "Governing Law",
        "This Agreement shall be governed by and construed in accordance with the laws of "
        "the State of Delaware, without regard to its conflict-of-laws principles.",
    )
    clause(
        doc, "9", "Venue",
        "The Parties irrevocably submit to the exclusive jurisdiction of the state and "
        "federal courts located in the State of California for any dispute arising out of "
        "or relating to this Agreement.",
    )
    doc.save("mutual-nda-synthetic.docx")


def build_safe() -> None:
    doc = base_doc("POST-MONEY SAFE (SIMPLE AGREEMENT FOR FUTURE EQUITY)")
    doc.add_paragraph(
        "This Post-Money Safe (this \"Safe\") is entered into as of 15 April 2026 (the "
        "\"Effective Date\"), by and between Northwind Robotics, Inc., a Delaware "
        "corporation (the \"Company\"), and Meridian Capital Partners, LP (the "
        "\"Investor\")."
    )
    doc.add_paragraph(
        "Recitals. The Investor is purchasing a Safe on the following terms: Purchase "
        "Amount: $250,000. Valuation Cap: $8,000,000. Discount Rate: 20%."
    )
    clause(
        doc, "1", "Terms",
        "Purchase Amount: $250,000. Valuation Cap: $10,000,000. Discount Rate: 20%.",
    )
    clause(
        doc, "2", "Events",
        "If there is an Equity Financing before this Safe expires or terminates, the "
        "Company will automatically issue to the Investor a number of shares of Safe "
        "Preferred Stock equal to the Purchase Amount divided by the Conversion Price. "
        "If there is a Liquidity Event, the Investor may elect to receive a cash payment "
        "equal to the Purchase Amount or convert into Common Stock.",
    )
    clause(
        doc, "3", "Most Favored Nation",
        "If the Company issues any subsequent Safe on terms more favorable than those of "
        "this Safe, this Safe shall automatically be amended to match those more favorable "
        "terms, without cap and without notice to the Investor.",
    )
    clause(
        doc, "4", "Conversion — Liquidation Preference",
        "Upon an Equity Financing, this Safe converts into shares of Series A Preferred "
        "Stock carrying a 2.0x participating liquidation preference.",
    )
    clause(
        doc, "5", "Definitions",
        "\"Conversion Price\" means the lower of (a) the Valuation Cap divided by the "
        "Company Capitalization, and (b) the price per share in the Equity Financing "
        "multiplied by (1 - Discount Rate). \"Company Capitalization\" means the sum of "
        "all shares of capital stock outstanding on a fully-diluted basis.",
    )
    clause(
        doc, "6", "Side Letter — Pro-Rata Rights (Exhibit B)",
        "The Investor shall have the right to purchase up to 50% of any future financing "
        "of the Company, regardless of the Investor's ownership percentage at that time.",
    )
    clause(
        doc, "7", "Governing Law",
        "This Safe shall be governed by and construed in accordance with the laws of the "
        "State of Delaware.",
    )
    clause(
        doc, "8", "Dispute Resolution",
        "Any dispute arising out of or relating to this Safe shall be finally resolved by "
        "arbitration in Singapore under the rules of the Singapore International Arbitration "
        "Centre (SIAC).",
    )
    doc.save("post-money-safe-synthetic.docx")


if __name__ == "__main__":
    build_nda()
    build_safe()
    print("fixtures regenerated")
