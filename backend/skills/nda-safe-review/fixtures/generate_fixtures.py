# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Generate the two synthetic fixtures for the nda-safe-review skill.

Both documents are realistic but fictional, and each carries deliberately
planted issues from the skill's five-family checklist. The planted issues are
the test oracle: expected-assertions.md lists, per fixture, the clause anchor,
the checklist family, the expected verdict and the expected disposition.
A review run (human or model) that misses a planted issue, or flags a clean
clause as an issue, fails the fixture.

Run:  python3 generate_fixtures.py   (writes the .docx next to this script)
Dependency-free: stdlib zipfile only.
"""
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"'
XML = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n'


def esc(text):
    return text.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;')


def para(text, bold=False, size=None):
    rpr = ''
    props = []
    if bold:
        props.append('<w:b/>')
    if size:
        props.append(f'<w:sz w:val="{size}"/>')
    if props:
        rpr = '<w:rPr>' + ''.join(props) + '</w:rPr>'
    return f'<w:p><w:r>{rpr}<w:t xml:space="preserve">{esc(text)}</w:t></w:r></w:p>'


def build_docx(path, title, paragraphs):
    body = [para(title, bold=True, size=32)]
    body += [para(t) for t in paragraphs]
    body.append('<w:sectPr><w:pgSz w:w="11906" w:h="16838"/>'
                '<w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>')
    document = f'{XML}<w:document {W}><w:body>' + ''.join(body) + '</w:body></w:document>'
    content_types = (f'{XML}<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
                     '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
                     '<Default Extension="xml" ContentType="application/xml"/>'
                     '<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
    rels = (f'{XML}<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
            '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
    with zipfile.ZipFile(path, 'w', zipfile.ZIP_DEFLATED) as z:
        z.writestr('[Content_Types].xml', content_types)
        z.writestr('_rels/.rels', rels)
        z.writestr('word/document.xml', document)
    print('wrote', path)


NDA = [
    "This Mutual Non-Disclosure Agreement (this \u201cAgreement\u201d) is entered into by and between Shenzhen Brightpath Technology Co., Ltd., a company organised under the laws of the People's Republic of China (\u201cBrightpath\u201d), and Northbeam Robotics, Inc., a Delaware corporation (\u201cNorthbeam\u201d). Each a \u201cParty\u201d, together the \u201cParties\u201d. The Parties wish to explore a potential supply and licensing relationship (the \u201cPurpose\u201d).",
    "1. Definition. \u201cConfidential Information\u201d means all non-public information disclosed by a Party (the \u201cDisclosing Party\u201d) to the other Party (the \u201cReceiving Party\u201d) in connection with the Purpose, whether oral, written or observed, including technical documentation, product roadmaps, pricing and customer lists.",
    "2. Obligations. The Receiving Party shall hold all Confidential Information in strict confidence, shall not disclose it to any third party, and shall not use it for any purpose other than the Purpose. The Receiving Party shall protect Confidential Information with at least the same degree of care it uses for its own confidential information, and in no event less than reasonable care.",
    "3. Term. The obligations in this Agreement apply to disclosures made for twelve (12) months from the date of this Agreement and survive for three (3) years from each disclosure.",
    "4. Exceptions. The obligations in Section 2 do not apply to information that the Receiving Party can demonstrate: (a) was already known to it without a duty of confidence; (b) is or becomes publicly available through no fault of the Receiving Party; (c) is received from a third party without a duty of confidence; or (d) is independently developed by the Receiving Party. If the Receiving Party is required by law, regulation or court order to disclose Confidential Information, it may disclose the information so required without notice to the Disclosing Party.",
    "5. Residuals. Notwithstanding Section 2, Northbeam may use, for any purpose and without restriction or payment, any and all information, including specific technical and commercial information, that is retained in the memory of its personnel who had authorised access to Brightpath's Confidential Information.",
    "6. Return of Materials. Upon the Disclosing Party's request, the Receiving Party shall promptly return or, at the Disclosing Party's election, destroy all materials containing Confidential Information and certify such destruction in writing.",
    "7. Feedback. If a Party provides any suggestions, ideas or feedback regarding the other Party's products or services (\u201cFeedback\u201d), all Feedback and any intellectual property rights therein shall be owned exclusively by Northbeam, and the providing Party hereby assigns all right, title and interest in such Feedback to Northbeam.",
    "8. Non-Circumvention. Brightpath shall not, for twenty-four (24) months, directly or indirectly approach, solicit or contract with any customer, supplier or partner of Northbeam that Brightpath became aware of through Confidential Information.",
    "9. Governing Law; Venue. This Agreement shall be governed by and construed in accordance with the laws of the State of New York, without regard to its conflict-of-laws rules. Any dispute arising out of or in connection with this Agreement shall be submitted to the exclusive jurisdiction of the competent people's court in Shenzhen, Guangdong, and the Parties waive any objection based on forum non conveniens.",
    "10. Entire Agreement. This Agreement is the entire agreement between the Parties concerning confidentiality in connection with the Purpose and may only be amended in a writing signed by both Parties.",
]

SAFE = [
    "This Simple Agreement for Future Equity (this \u201cSAFE\u201d) is entered into between Meridian Labs Pte. Ltd., a company incorporated in Singapore (the \u201cCompany\u201d), and Harbourview Ventures LP (the \u201cInvestor\u201d), for an investment amount of USD 500,000 (the \u201cPurchase Amount\u201d).",
    "1. Terms. Valuation Cap: USD 8,000,000. Discount Rate: 20%. This SAFE is one of a series of simple agreements for future equity issued by the Company to investors on varying terms.",
    "2. Conversion. Upon an Equity Financing, the Purchase Amount shall convert into that number of shares of the preferred stock issued in such financing equal to the Purchase Amount divided by the Conversion Price. The \u201cConversion Price\u201d is the price per share equal to the Valuation Cap divided by the Company Capitalization. \u201cCompany Capitalization\u201d means the sum of all shares of capital stock issued and outstanding immediately prior to the Equity Financing, excluding all SAFEs and other convertible instruments and excluding any increase in the option pool contemplated by the Equity Financing.",
    "3. Liquidity and Dissolution. A \u201cDissolution Event\u201d includes (a) the voluntary termination of operations of the Company, (b) a general assignment for the benefit of the Company's creditors, and (c) any acquisition of the Company by another entity, whether by merger, share purchase or asset sale. Upon a Dissolution Event, the Investor shall be entitled to receive, in priority to any payment to any other stockholder of the Company, an amount equal to the Purchase Amount.",
    "4. Most Favored Nation. If the Company issues any subsequent SAFE with terms more favourable to the holder than the terms of this SAFE, the Investor may elect to exchange this SAFE for the subsequent SAFE. The Company shall have no obligation to notify the Investor of any subsequent SAFE or of its terms.",
    "5. Governing Law. This SAFE shall be governed by the laws of the State of Delaware. The rights of the Investor upon conversion, including the class and series of stock issuable, shall be determined under the Delaware General Corporation Law as if the Company were a Delaware corporation.",
    "6. Entire Agreement. This SAFE (including Annex 1) constitutes the entire agreement of the Parties with respect to the subject matter hereof.",
    "ANNEX 1 - SIDE LETTER. In consideration of the Investor's investment, the Company grants the Investor a pro-rata right to participate in future equity financings of the Company, on the terms set out in Section 5.2 of this SAFE. The Investor's pro-rata share shall be calculated by reference to its percentage of the Company Capitalization. This Annex is for the benefit of the Investor only and shall not be disclosed to other holders of SAFEs.",
]

if __name__ == '__main__':
    build_docx(HERE / 'nda-synthetic.docx', 'Mutual Non-Disclosure Agreement (synthetic fixture)', NDA)
    build_docx(HERE / 'safe-synthetic.docx', 'Simple Agreement for Future Equity (synthetic fixture)', SAFE)
