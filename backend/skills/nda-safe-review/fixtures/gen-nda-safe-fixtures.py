# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Generate two synthetic test fixtures for the NDA & SAFE Review skill (bounty #1936).

Fixture 1: Cross-Border Mutual NDA with planted defects:
  D1 - Governing law / venue mismatch (English law, Beijing arbitration)
  D2 - Residual information clause with no scope limit
  D3 - IP carve-out allows "general skills" without restriction
  D4 - No survival clause for confidentiality obligations

Fixture 2: Post-money SAFE with planted defects:
  D1 - MFN clause with no amount threshold
  D2 - Pro-rata rights include SPV without transfer restriction
  D3 - Liquidation preference: participating preferred with no cap
  D4 - Conversion cap does not account for unissued SAFE pool

    python gen_nda_safe_fixtures.py

Writes:
  mutual-nda-fixture.docx
  post-money-safe-fixture.docx
"""
import pathlib
import zipfile
import io

W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
NS_W = f'xmlns:w="{W}"'

_id = iter(range(1, 9999))


def nid():
    return next(_id)


def run(text, bold=False):
    rpr = '<w:rPr><w:b/></w:rPr>' if bold else ''
    text = text.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;')
    return f'<w:r>{rpr}<w:t xml:space="preserve">{text}</w:t></w:r>'


def p(inner, ppr=''):
    return f'<w:p>{("<w:pPr>" + ppr + "</w:pPr>") if ppr else ""}{inner}</w:p>'


def heading(text, level=1):
    ppr = f'<w:pStyle w:val="Heading{level}"/>'
    return p(run(text, bold=True), ppr)


def sect():
    return '<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>'


def pkg_base():
    return {
        '_rels/.rels': (
            '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
            '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
            '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>'
            '</Relationships>'
        ),
    }


def content_types():
    return (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
        '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
        '<Default Extension="xml" ContentType="application/xml"/>'
        '<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>'
        '</Types>'
    )


def write_docx(parts):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, 'w', zipfile.ZIP_DEFLATED) as z:
        for name, xml in parts.items():
            info = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(info, xml.encode('utf-8') if isinstance(xml, str) else xml)
    return buf.getvalue()


# ─────────────────────────────────────────────────────────────────────────────
# Fixture 1: Cross-Border Mutual NDA
# Planted defects for the NDA & SAFE Review skill
# ─────────────────────────────────────────────────────────────────────────────
def gen_mutual_nda():
    body = (
        heading('MUTUAL NON-DISCLOSURE AGREEMENT', 1)
        + p(run('This Mutual Non-Disclosure Agreement (this ') + run('"Agreement"', bold=True)
            + run(') is entered into as of November 1, 2026, between:'))
        + p(run('Sunrise Technologies Ltd., a company incorporated under the laws of England and Wales, '
                'with its principal office at 10 King Street, London EC2V 8BB (') + run('"Party A"', bold=True) + run('); and'))
        + p(run('Beijing Horizon AI Co., Ltd. (北京地平线人工智能有限公司), a company incorporated under the laws of the '
                'People\'s Republic of China, with its principal office at 中关村科技园区海淀园, Beijing 100085 (') + run('"Party B"', bold=True) + run(').'))

        + heading('1. Purpose', 2)
        + p(run('The parties intend to explore a potential business collaboration regarding AI model deployment '
                '(the ') + run('"Purpose"', bold=True) + run(') and may disclose Confidential Information to each other.'))

        + heading('2. Definition of Confidential Information', 2)
        + p(run('"') + run('Confidential Information', bold=True) + run('" means any non-public information disclosed '
                'by one party (the ') + run('"Disclosing Party"', bold=True) + run(') to the other party (the ')
            + run('"Receiving Party"', bold=True) + run('), whether disclosed orally, in writing, or by any other means, '
                'that is designated as confidential or that reasonably should be understood to be confidential '
                'given the nature of the information and the circumstances of disclosure.'))
        # D3: Broad IP carve-out - "general skills"
        + p(run('Confidential Information does not include information that: (a) is or becomes publicly known '
                'through no breach of this Agreement; (b) was rightfully known to the Receiving Party before '
                'disclosure; (c) is rightfully obtained from a third party without restriction; or (d) is '
                'independently developed by the Receiving Party\'s employees using only their ') + run('general skills, '
                'knowledge and experience', bold=True) + run(' without reference to the Confidential Information.'))

        + heading('3. Obligations of Confidentiality', 2)
        + p(run('Each Receiving Party agrees to: (a) hold the Disclosing Party\'s Confidential Information in '
                'strict confidence; (b) not disclose such Confidential Information to any third party without '
                'prior written consent; and (c) use such Confidential Information solely for the Purpose.'))
        # D2: Residual information clause with no scope limit
        + p(run('Notwithstanding the foregoing, the Receiving Party may use ') + run('Residual Information', bold=True)
            + run(' for any purpose, including competing with the Disclosing Party, without payment or obligation. '
                '"Residual Information" means any information retained in the unaided memories of the Receiving '
                'Party\'s personnel without intentional memorization following their authorized access to '
                'Confidential Information.'))

        + heading('4. Term', 2)
        + p(run('This Agreement shall commence on the Effective Date and continue for a period of two (2) years, '
                'unless terminated earlier by either party upon thirty (30) days\' prior written notice.'))
        # D4: No survival clause — confidentiality obligations end with the agreement
        + p(run('Upon termination or expiration of this Agreement, each party shall promptly return or destroy '
                'all Confidential Information of the other party.'))

        + heading('5. Intellectual Property', 2)
        + p(run('Nothing in this Agreement grants either party any rights in or to the Confidential Information '
                'of the other party, except the right to use such information for the Purpose. Each party retains '
                'all intellectual property rights in its Confidential Information.'))

        + heading('6. Governing Law and Dispute Resolution', 2)
        # D1: English law but Beijing arbitration — mismatch
        + p(run('This Agreement shall be governed by and construed in accordance with ') + run('English law', bold=True) + run('.'))
        + p(run('Any dispute arising out of or in connection with this Agreement shall be finally resolved by '
                'binding arbitration administered by the ') + run('Beijing Arbitration Commission (BAC)', bold=True)
            + run(', in accordance with its then-current arbitration rules, with the seat of arbitration in ')
            + run('Beijing', bold=True) + run(' and proceedings conducted in Mandarin Chinese.'))

        + heading('7. General', 2)
        + p(run('This Agreement constitutes the entire agreement between the parties with respect to the '
                'subject matter hereof and supersedes all prior and contemporaneous understandings, negotiations '
                'and agreements.'))
        + p(run('IN WITNESS WHEREOF, the parties have executed this Agreement as of the date first written above.'))
        + sect()
    )

    doc_xml = f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document {NS_W}><w:body>{body}</w:body></w:document>'
    parts = pkg_base()
    parts['[Content_Types].xml'] = content_types()
    parts['word/_rels/document.xml.rels'] = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>'
    )
    parts['word/document.xml'] = doc_xml
    return write_docx(parts)


# ─────────────────────────────────────────────────────────────────────────────
# Fixture 2: Post-Money SAFE
# Planted defects for the NDA & SAFE Review skill
# ─────────────────────────────────────────────────────────────────────────────
def gen_post_money_safe():
    body = (
        heading('SIMPLE AGREEMENT FOR FUTURE EQUITY', 1)
        + p(run('THIS CERTIFIES THAT in exchange for the payment by ') + run('Meridian Ventures LLC', bold=True)
            + run(' (the ') + run('"Investor"', bold=True) + run(') of USD 500,000 (the ')
            + run('"Purchase Amount"', bold=True) + run(') on or about November 1, 2026, ')
            + run('NovaStar Inc.', bold=True) + run(', a Delaware corporation (the ') + run('"Company"', bold=True)
            + run('), hereby issues to the Investor the right to certain shares of the Company\'s '
                'Capital Stock, subject to the terms set forth below.'))

        + heading('1. Events', 2)
        + p(run('1.1 ') + run('Equity Financing', bold=True) + run('. Upon the closing of the next equity financing '
                'of at least USD 1,000,000 in a single transaction (an ') + run('"Equity Financing"', bold=True)
            + run('), the Purchase Amount shall automatically convert into shares of the same class of Capital '
                'Stock issued to investors in the Equity Financing, at the lower of: (a) the ') + run('Conversion Cap', bold=True)
            + run(' of USD 10,000,000 (post-money, calculated on a Fully Diluted Basis as of immediately prior '
                'to the closing of the Equity Financing, ') + run('including all issued and outstanding SAFEs', bold=True)
            + run(', but ') + run('excluding unissued SAFEs and ungranted options reserved under the equity incentive pool', bold=True)
            + run('); or (b) the ') + run('Discount Rate', bold=True) + run(' of 80% of the per share price paid by other investors.'))

        + heading('2. Definitions', 2)
        + p(run('"') + run('Fully Diluted Basis', bold=True) + run('" means as of the relevant date, the number of '
                'shares of Capital Stock outstanding, assuming full conversion or exercise of all outstanding '
                'convertible securities, options and warrants.'))
        + p(run('"') + run('Pro-Rata Rights', bold=True) + run('" means the right of the Investor to participate '
                'in future equity financings to maintain its pro-rata ownership percentage.'))

        + heading('3. MFN Provisions', 2)
        # D1: MFN with no amount threshold — triggers for any subsequent SAFE
        + p(run('If the Company issues another SAFE after the date of this Agreement with terms more favourable '
                'to the new investor than the terms of this SAFE, the Company shall promptly notify the Investor '
                'and the Investor may elect, at its sole discretion, to have this SAFE amended to reflect such '
                'more favourable terms. This Most-Favoured-Nation right applies to ') + run('any SAFE', bold=True)
            + run(' subsequently issued by the Company, regardless of the Purchase Amount of such subsequent SAFE.'))

        + heading('4. Pro-Rata Rights', 2)
        # D2: Pro-rata includes SPV without transfer restriction
        + p(run('Subject to the requirements of applicable securities laws, the Investor shall have the right '
                'to participate in the next Equity Financing on a pro-rata basis (calculated based on the '
                'Investor\'s ownership on a Fully Diluted Basis immediately prior to such Equity Financing). '
                'The Investor may exercise this right directly or through a ') + run('Special Purpose Vehicle (SPV)', bold=True)
            + run(' or any affiliated entity designated by the Investor, without restriction on the identity '
                'of such SPV or affiliate.'))

        + heading('5. Conversion', 2)
        + p(run('Upon an Equity Financing, this SAFE shall convert into a number of shares of Preferred Stock '
                'equal to the Purchase Amount divided by the lower of the Conversion Cap Price or the Discount Price.'))
        # D3: Participating preferred with no cap
        + p(run('The Preferred Stock issued upon conversion shall be ') + run('participating preferred stock', bold=True)
            + run(' with a liquidation preference of 1x the original purchase price, plus accrued and unpaid '
                'dividends. Following payment of the liquidation preference, the Preferred Stock shall participate ')
            + run('on an as-converted basis in any remaining proceeds, without cap or limitation', bold=True)
            + run('.'))

        + heading('6. Liquidity Event', 2)
        + p(run('In the event of a Liquidity Event (as defined below) prior to an Equity Financing, the Investor '
                'shall be entitled to receive the greater of: (a) 1x the Purchase Amount; or (b) the amount the '
                'Investor would receive if this SAFE were converted immediately prior to such Liquidity Event at '
                'the Conversion Cap.'))

        + heading('7. Governing Law', 2)
        + p(run('This Agreement shall be governed by and construed in accordance with the laws of the State of '
                'Delaware, without regard to conflict of laws principles. Any disputes shall be resolved by '
                'binding arbitration in San Francisco, California under the rules of JAMS.'))

        + heading('8. Miscellaneous', 2)
        + p(run('This SAFE is not transferable by the Investor without the prior written consent of the Company. '
                'This Agreement constitutes the full and entire understanding and agreement between the parties '
                'with regard to the subjects hereof.'))
        + p(run('IN WITNESS WHEREOF, the undersigned have executed this SAFE as of the date first written above.'))
        + sect()
    )

    doc_xml = f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document {NS_W}><w:body>{body}</w:body></w:document>'
    parts = pkg_base()
    parts['[Content_Types].xml'] = content_types()
    parts['word/_rels/document.xml.rels'] = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>'
    )
    parts['word/document.xml'] = doc_xml
    return write_docx(parts)


if __name__ == '__main__':
    out_dir = pathlib.Path(__file__).parent

    fixtures = {
        'mutual-nda-fixture.docx': gen_mutual_nda(),
        'post-money-safe-fixture.docx': gen_post_money_safe(),
    }
    for name, data in fixtures.items():
        path = out_dir / name
        path.write_bytes(data)
        print(f'Wrote {path} ({len(data)} bytes)')
