#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Generate the synthetic fixtures for the cross-border-nda-safe-review skill:

    mutual-nda-us-prc.docx      Mutual NDA, New York company x Shenzhen company, EN with ZH parallel clauses
    post-money-safe-cayman.docx Post-money SAFE (adapted, NOT the Y Combinator form) for a Cayman issuer
    planted-issues.json         every planted issue: file, checklist code, verbatim anchor, what is wrong

All parties, people, amounts and dates are fictional. The texts are test material with deliberate
defects, not templates and not legal advice. Deterministic: fixed content and zip timestamps, so
re-running produces byte-identical files.

    python3 fixtures/cross-border-review/gen-cross-border-fixtures.py
"""
import json
import pathlib
import zipfile
from xml.sax.saxutils import escape

W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
HERE = pathlib.Path(__file__).resolve().parent
NOTE = 'SYNTHETIC TEST FIXTURE - fictional parties, deliberately defective, not legal advice. 合成测试夹具：虚构当事人，故意植入缺陷，不构成法律意见。'

NDA = [
    ('h', 'MUTUAL NON-DISCLOSURE AGREEMENT 双向保密协议'),
    ('p', NOTE),
    ('p', 'This Mutual Non-Disclosure Agreement (the "Agreement") is entered into as of March 2, 2026 (the "Effective Date") '
          'between Example Orchard Labs, Inc., a Delaware corporation with its principal office in New York ("Orchard"), and '
          'Jade River Synthetic Technology (Shenzhen) Co., Ltd. (玉河合成科技（深圳）有限公司), a limited liability company '
          'organized under the laws of the People\'s Republic of China ("Jade River").'),
    ('p', '1. Purpose. The parties wish to evaluate a potential joint development of warehouse robotics software (the "Purpose").'),
    ('p', '2. Confidential Information. "Confidential Information" means all non-public information disclosed by a party (the '
          '"Disclosing Party") to the other party (the "Receiving Party"), whether oral, written or electronic, that is marked '
          'confidential or would reasonably be understood to be confidential.'),
    ('p', '3. Obligations. The Receiving Party shall use Confidential Information solely for the Purpose and protect it with at '
          'least reasonable care.'),
    ('p', '4. Term. The obligations under this Agreement survive for five (5) years after the Effective Date.'),
    ('p', '第4条 期限。本协议项下的保密义务自生效日起三（3）年内有效。'),
    ('p', '5. Residuals. Notwithstanding anything to the contrary, either party may use for any purpose the Residuals, meaning '
          'information in intangible form, including ideas, concepts, know-how and techniques, retained in the unaided memory '
          'of its personnel who had access to Confidential Information, and no party shall be obligated to restrict the work '
          'assignments of such personnel or to pay any royalty for such use.'),
    ('p', '6. Feedback and Derivatives. Any suggestions or feedback provided by the Receiving Party regarding the Disclosing '
          'Party\'s products, and all improvements, modifications and derivative works made by either party that are based on '
          'or derived from the Disclosing Party\'s Confidential Information, shall be the sole and exclusive property of the '
          'Disclosing Party, and the Receiving Party hereby assigns all right, title and interest therein to the Disclosing Party.'),
    ('p', '7. No License. Nothing in this Agreement grants the Receiving Party any license or other right in the Disclosing '
          'Party\'s intellectual property, except as provided in Sections 5 and 6.'),
    ('p', '8. Remedies. Each party may seek injunctive relief in any court of competent jurisdiction without posting a bond.'),
    ('p', '9. Governing Law. This Agreement shall be governed by and construed in accordance with the laws of the State of New '
          'York, without regard to its conflict of laws principles.'),
    ('p', '10. Dispute Resolution. Any dispute arising out of or in connection with this Agreement shall be submitted to the China '
          'International Economic and Trade Arbitration Commission (CIETAC) for arbitration in Hong Kong in accordance with the '
          'HKIAC Administered Arbitration Rules.'),
    ('p', '第10条 争议解决。因本协议引起的或与本协议有关的任何争议，应提交深圳国际仲裁院在深圳仲裁。'),
    ('p', '11. Jurisdiction. Each party irrevocably submits to the exclusive jurisdiction of the state and federal courts located '
          'in New York County, New York, for any action arising out of this Agreement.'),
    ('p', '12. Personal Data. Jade River may disclose to Orchard datasets containing personal information of its warehouse '
          'employees in China for the Purpose.'),
    ('p', '13. Language. This Agreement is executed in English and Chinese.'),
    ('p', 'EXAMPLE ORCHARD LABS, INC.  By: ____________  Name: Avery Quill (fictional)  Title: CEO'),
    ('p', '玉河合成科技（深圳）有限公司（盖章）  法定代表人：陆知微（虚构）'),
]

SAFE = [
    ('h', 'SAFE (Simple Agreement for Future Equity) - Post-Money Valuation Cap 未来股权简单协议（投后估值上限）'),
    ('p', NOTE + ' Adapted for testing; this is not the Y Combinator form.'),
    ('p', 'THIS CERTIFIES THAT in exchange for the payment by Kestrel Pine Ventures Fund I, L.P. (the "Investor") of $500,000 '
          '(the "Purchase Amount") on or about April 6, 2026, Lumen Atoll Holdings, a Delaware corporation (the "Company"), '
          'issues to the Investor the right to certain shares of the Company\'s Capital Stock, subject to the terms described below.'),
    ('p', 'The "Post-Money Valuation Cap" is $12,000,000.'),
    ('p', '1. Events'),
    ('p', '(a) Equity Financing. If there is an Equity Financing before the termination of this Safe, on the initial closing of '
          'such Equity Financing, this Safe will automatically convert into the number of shares of Safe Preferred Stock equal '
          'to the Purchase Amount divided by the Conversion Price.'),
    ('p', '(b) Liquidity Event. If there is a Liquidity Event before the termination of this Safe, the Investor will '
          'automatically be entitled to receive a portion of Proceeds, due and payable immediately prior to the closing of the '
          'Liquidity Event, equal to two times (2x) the Purchase Amount (the "Cash-Out Amount").'),
    ('p', '(c) Dissolution Event. If there is a Dissolution Event before the termination of this Safe, the Investor will '
          'automatically be entitled to receive a portion of Proceeds equal to the Purchase Amount, payable on par with payments '
          'for Common Stock.'),
    ('p', '(d) Liquidation Priority. In a Liquidity Event or Dissolution Event, the Investor\'s right to receive its Cash-Out '
          'Amount is senior to payments for other Safes and Preferred Stock.'),
    ('p', '2. Definitions'),
    ('p', '"Company Capitalization" is calculated as of immediately prior to the Equity Financing and includes all shares of '
          'Capital Stock issued and outstanding, excluding all Converting Securities and the Unissued Option Pool.'),
    ('p', '"Conversion Price" means the Post-Money Valuation Cap divided by the Company Capitalization.'),
    ('p', '3. Most Favored Nation. If the Company issues any Subsequent Convertible Securities or grants any side letter rights '
          '(including pro rata rights, information rights, board observer rights or fee waivers) to any other investor prior to '
          'termination of this Safe, such terms shall automatically apply to this Safe without further action by the Company or '
          'the Investor.'),
    ('p', '4. Side Letter. Concurrently herewith, the Company and the Investor are entering into a side letter granting the '
          'Investor the right to purchase its pro rata share of Standard Preferred Stock and of all subsequent equity financings '
          'of the Company, which right shall survive the Equity Financing.'),
    ('p', '5. Company Representations'),
    ('p', '(e) Intellectual Property. To its knowledge, the Company owns or possesses sufficient rights to all intellectual '
          'property necessary for its business, other than the robotics control software developed by its founder, which is '
          'owned by the founder\'s affiliate Lumen Atoll Technology (Hangzhou) Co., Ltd. and licensed to the Company on a '
          'non-exclusive basis.'),
    ('p', '(f) Regulatory. The Investor acknowledges that the Company\'s founder is a PRC resident; no registration with SAFE is '
          'required in connection with this Safe.'),
    ('p', '6. Miscellaneous'),
    ('p', '(h) Governing Law. This Safe and all rights and obligations hereunder are governed by the laws of the State of '
          'Delaware, without regard to the conflicts of law provisions of such jurisdiction.'),
    ('p', '(i) Disputes. Any dispute arising out of this Safe shall be finally resolved by arbitration administered by the '
          'Singapore International Arbitration Centre (SIAC), provided that the courts of the State of Delaware shall have '
          'exclusive jurisdiction over any dispute relating to this Safe.'),
    ('p', 'LUMEN ATOLL HOLDINGS, an exempted company incorporated in the Cayman Islands  By: ____________  '
          'Name: Rowan Ember (fictional)  Title: Director'),
    ('p', 'INVESTOR: KESTREL PINE VENTURES FUND I, L.P.  By: ____________  Name: Jordan Vale (fictional)'),
]

# (file, checklist code, verbatim anchor inside one paragraph, what is wrong)
PLANTED = [
    ('mutual-nda-us-prc.docx', 'G2', 'China International Economic and Trade Arbitration Commission (CIETAC) for arbitration in Hong Kong in accordance with the HKIAC Administered Arbitration Rules',
     'Institution and rules mismatch: CIETAC named as the institution but HKIAC rules chosen (pathological clause).'),
    ('mutual-nda-us-prc.docx', 'G1', 'exclusive jurisdiction of the state and federal courts located in New York County',
     'Exclusive New York court jurisdiction contradicts the arbitration clause; a New York judgment may be hard to enforce against assets in the PRC.'),
    ('mutual-nda-us-prc.docx', 'B1', '应提交深圳国际仲裁院在深圳仲裁',
     'Chinese parallel text names a different institution and seat (SCIA, Shenzhen) than the English text.'),
    ('mutual-nda-us-prc.docx', 'B1', '自生效日起三（3）年内有效',
     'Chinese term (3 years) differs from English term (5 years).'),
    ('mutual-nda-us-prc.docx', 'B2', 'This Agreement is executed in English and Chinese.',
     'No language-precedence clause although the two versions conflict.'),
    ('mutual-nda-us-prc.docx', 'R1', 'either party may use for any purpose the Residuals',
     'Residuals clause with no carve-out for patents, copyrights, trade secrets, source code or personal data, and no intentional-memorisation exclusion.'),
    ('mutual-nda-us-prc.docx', 'I1', 'all improvements, modifications and derivative works made by either party',
     'Feedback and derivatives assigned to the Disclosing Party, capturing the Receiving Party\'s own development.'),
    ('mutual-nda-us-prc.docx', 'I2', 'except as provided in Sections 5 and 6',
     'No reservation of background IP or independent-development carve-out; Sections 5 and 6 operate as a licence and an assignment.'),
    ('mutual-nda-us-prc.docx', 'X1', 'datasets containing personal information of its warehouse employees in China',
     'Cross-border transfer of PRC personal information with no PIPL mechanism or allocation of responsibility.'),
    ('post-money-safe-cayman.docx', 'G3', 'Lumen Atoll Holdings, a Delaware corporation',
     'Issuer described as a Delaware corporation in the preamble but as a Cayman exempted company in the signature block.'),
    ('post-money-safe-cayman.docx', 'G1', 'provided that the courts of the State of Delaware shall have exclusive jurisdiction',
     'SIAC arbitration and exclusive Delaware court jurisdiction in the same clause contradict each other.'),
    ('post-money-safe-cayman.docx', 'L2', 'equal to two times (2x) the Purchase Amount',
     'Liquidity Event payout of 2x the Purchase Amount instead of the greater of the Purchase Amount and the Conversion Amount.'),
    ('post-money-safe-cayman.docx', 'L3', 'payable on par with payments for Common Stock',
     'Dissolution payout on par with Common Stock instead of senior to Common Stock.'),
    ('post-money-safe-cayman.docx', 'L1', 'is senior to payments for other Safes and Preferred Stock',
     'Priority senior to other Safes and Preferred Stock instead of on par with them.'),
    ('post-money-safe-cayman.docx', 'L4', 'excluding all Converting Securities and the Unissued Option Pool',
     'Company Capitalization excludes Converting Securities and the option pool, which breaks post-money conversion mechanics.'),
    ('post-money-safe-cayman.docx', 'M1', 'such terms shall automatically apply to this Safe without further action',
     'MFN imports every side-letter right automatically, with no notice or investor election and beyond Subsequent Convertible Securities terms.'),
    ('post-money-safe-cayman.docx', 'M2', 'and of all subsequent equity financings of the Company, which right shall survive the Equity Financing',
     'Pro rata side letter extended to all future financings and surviving the Equity Financing.'),
    ('post-money-safe-cayman.docx', 'I3', 'owned by the founder\'s affiliate Lumen Atoll Technology (Hangzhou) Co., Ltd. and licensed to the Company on a non-exclusive basis',
     'Core IP held by a PRC affiliate and only licensed non-exclusively to the issuer.'),
    ('post-money-safe-cayman.docx', 'X2', 'no registration with SAFE is required',
     '"SAFE" here means the State Administration of Foreign Exchange; the statement that no foreign-exchange registration is required for a PRC-resident founder is unsupported.'),
]


def para(text, heading=False):
    ppr = '<w:pPr><w:pStyle w:val="Heading1"/></w:pPr>' if heading else ''
    return f'<w:p>{ppr}<w:r><w:t xml:space="preserve">{escape(text)}</w:t></w:r></w:p>'


def write_docx(name, paragraphs):
    body = ''.join(para(t, k == 'h') for k, t in paragraphs)
    body += '<w:sectPr><w:pgSz w:w="12240" w:h="15840"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>'
    parts = {
        '[Content_Types].xml': '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/></Types>',
        '_rels/.rels': '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>',
        'word/_rels/document.xml.rels': '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>',
        'word/styles.xml': f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:styles xmlns:w="{W}"><w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style><w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/><w:pPr><w:outlineLvl w:val="0"/></w:pPr><w:rPr><w:b/><w:sz w:val="28"/></w:rPr></w:style></w:styles>',
        'word/document.xml': f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="{W}"><w:body>{body}</w:body></w:document>',
    }
    with zipfile.ZipFile(HERE / name, 'w', zipfile.ZIP_DEFLATED) as z:
        for part, xml in parts.items():
            info = zipfile.ZipInfo(part, date_time=(2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(info, xml.encode('utf-8'))


docs = {'mutual-nda-us-prc.docx': NDA, 'post-money-safe-cayman.docx': SAFE}
for file, code, anchor, issue in PLANTED:
    hits = sum(t.count(anchor) for _, t in docs[file])
    assert hits == 1, f'{file} {code}: anchor must occur exactly once, found {hits}: {anchor}'
for name, paragraphs in docs.items():
    write_docx(name, paragraphs)
manifest = [{'file': f, 'checklist': c, 'anchor': a, 'issue': i} for f, c, a, i in PLANTED]
(HERE / 'planted-issues.json').write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
print('wrote', ', '.join(docs), 'and planted-issues.json')
