# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Generate four synthetic DOCX stress fixtures for the LOWA revision round-trip guard.
Tests nested tables, footnotes/endnotes, headers/footers, and mixed CJK+Latin tracked changes.

    python gen_stress_fixtures.py

Writes:
  stress-nested-tables.docx
  stress-footnotes-endnotes.docx
  stress-headers-footers.docx
  stress-mixed-cjk-latin.docx
"""
import pathlib
import zipfile
import io

W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
CT_RELS = 'application/vnd.openxmlformats-package.relationships+xml'
CT_XML = 'application/xml'
CT_DOC = 'application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml'
CT_FN = 'application/vnd.openxmlformats-officedocument.wordprocessingml.footnotes+xml'
CT_EN = 'application/vnd.openxmlformats-officedocument.wordprocessingml.endnotes+xml'
CT_HDR = 'application/vnd.openxmlformats-officedocument.wordprocessingml.header+xml'
CT_FTR = 'application/vnd.openxmlformats-officedocument.wordprocessingml.footer+xml'

NS_W = f'xmlns:w="{W}"'
NS_R = 'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"'

A1 = 'w:author="Lin Wei" w:date="2026-11-01T10:00:00Z"'
A2 = 'w:author="Marc Dupont" w:date="2026-11-02T14:30:00Z"'

_id = iter(range(1, 9999))


def nid():
    return next(_id)


def run(text, lang=None):
    rpr = f'<w:rPr><w:lang w:val="{lang}"/></w:rPr>' if lang else ''
    return f'<w:r>{rpr}<w:t xml:space="preserve">{text}</w:t></w:r>'


def ins(author, text, lang=None):
    return f'<w:ins w:id="{nid()}" {author}>{run(text, lang)}</w:ins>'


def dele(author, text, lang=None):
    rpr = f'<w:rPr><w:lang w:val="{lang}"/></w:rPr>' if lang else ''
    return f'<w:del w:id="{nid()}" {author}><w:r>{rpr}<w:delText xml:space="preserve">{text}</w:delText></w:r></w:del>'


def p(inner, ppr=''):
    return f'<w:p>{ppr}{inner}</w:p>'


def sect():
    return '<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>'


def cell(inner, w=4000):
    return f'<w:tc><w:tcPr><w:tcW w:w="{w}" w:type="dxa"/></w:tcPr>{p(inner)}</w:tc>'


def merged_cell(inner, span=2, w=8000):
    return f'<w:tc><w:tcPr><w:tcW w:w="{w}" w:type="dxa"/><w:gridSpan w:val="{span}"/></w:tcPr>{p(inner)}</w:tc>'


def pkg_base():
    return {
        '_rels/.rels': '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
                       '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
                       '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>'
                       '</Relationships>',
    }


def content_types(*overrides):
    defaults = (
        f'<Default Extension="rels" ContentType="{CT_RELS}"/>'
        f'<Default Extension="xml" ContentType="{CT_XML}"/>'
        f'<Override PartName="/word/document.xml" ContentType="{CT_DOC}"/>'
    )
    return (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
        + defaults + ''.join(overrides) +
        '</Types>'
    )


def write_docx(filename, parts):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, 'w', zipfile.ZIP_DEFLATED) as z:
        for name, xml in parts.items():
            info = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(info, xml.encode('utf-8') if isinstance(xml, str) else xml)
    return buf.getvalue()


# ─────────────────────────────────────────────────────────────────────────────
# Fixture 1: Nested tables + merged cells
# ─────────────────────────────────────────────────────────────────────────────
def gen_nested_tables():
    # Inner table inside a cell of the outer table
    inner_tbl = (
        '<w:tbl><w:tblPr><w:tblW w:w="3000" w:type="dxa"/>'
        '<w:tblBorders><w:top w:val="single" w:sz="4" w:space="0" w:color="000000"/>'
        '<w:left w:val="single" w:sz="4" w:space="0" w:color="000000"/>'
        '<w:bottom w:val="single" w:sz="4" w:space="0" w:color="000000"/>'
        '<w:right w:val="single" w:sz="4" w:space="0" w:color="000000"/>'
        '</w:tblBorders></w:tblPr>'
        '<w:tblGrid><w:gridCol w:w="1500"/><w:gridCol w:w="1500"/></w:tblGrid>'
        f'<w:tr>{cell(run("Fee") + ins(A1, " (incl. VAT)"), 1500)}{cell(dele(A2, "RMB 100,000") + ins(A2, "RMB 120,000"), 1500)}</w:tr>'
        f'<w:tr>{cell(ins(A1, "Travel"), 1500)}{cell(ins(A1, "at cost"), 1500)}</w:tr>'
        '</w:tbl>'
    )

    outer_tbl = (
        '<w:tbl><w:tblPr><w:tblW w:w="8000" w:type="dxa"/></w:tblPr>'
        '<w:tblGrid><w:gridCol w:w="4000"/><w:gridCol w:w="4000"/></w:tblGrid>'
        # Row 1: merged header cell spanning 2 columns
        f'<w:tr>{merged_cell(ins(A1, "Payment Schedule (amended)"), span=2, w=8000)}</w:tr>'
        # Row 2: left cell contains a nested table, right cell has plain text with tracked change
        f'<w:tr><w:tc><w:tcPr><w:tcW w:w="4000" w:type="dxa"/></w:tcPr>{p(inner_tbl)}</w:tc>'
        f'{cell(run("Note: ") + dele(A2, "see Annex A") + ins(A2, "see Annex B"), 4000)}</w:tr>'
        # Row 3: entire row inserted by A2
        f'<w:tr><w:trPr><w:ins w:id="{nid()}" {A2}/></w:trPr>'
        f'{cell(ins(A2, "Late fee"), 4000)}{cell(ins(A2, "0.05% per day"), 4000)}</w:tr>'
        '</w:tbl>'
    )

    body = (
        p(run("Article 1: Payment Terms"))
        + p(run("The following schedule applies:"))
        + outer_tbl
        + p(run("All amounts exclude applicable taxes unless stated otherwise."))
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
    return write_docx('stress-nested-tables.docx', parts)


# ─────────────────────────────────────────────────────────────────────────────
# Fixture 2: Footnotes + endnotes with tracked changes
# ─────────────────────────────────────────────────────────────────────────────
def gen_footnotes_endnotes():
    fn_id1 = nid()
    fn_id2 = nid()
    en_id1 = nid()

    body = (
        p(run("Article 2: Confidentiality")
          + f'<w:r><w:rPr><w:vertAlign w:val="superscript"/></w:rPr><w:t>1</w:t></w:r>'
          + f'<w:r><w:footnoteReference w:id="{fn_id1}"/></w:r>'
          + run(". Each party shall keep ")
          + dele(A1, "all information")
          + ins(A1, "Confidential Information")
          + run(" strictly confidential.")
          + f'<w:r><w:footnoteReference w:id="{fn_id2}"/></w:r>')
        + p(run("Article 3: Term")
          + run(". This Agreement shall remain in force for ")
          + dele(A2, "two (2)")
          + ins(A2, "three (3)")
          + run(" years.")
          + f'<w:r><w:endnoteReference w:id="{en_id1}"/></w:r>')
        + sect()
    )

    # Footnote 1: tracked insertion in the footnote body
    fn1_body = p(
        run("\"Confidential Information\" means all non-public information ")
        + ins(A1, "disclosed in writing or orally ")
        + run("in connection with this Agreement.")
    )
    # Footnote 2: tracked deletion in the footnote body
    fn2_body = p(
        run("The parties ")
        + dele(A2, "may agree in writing to extend this obligation")
        + ins(A2, "shall agree in writing to any extension")
        + run(".")
    )
    # Endnote 1: tracked changes in endnote
    en1_body = p(
        run("Automatic renewal for ")
        + dele(A2, "one (1) year")
        + ins(A2, "successive one-year periods")
        + run(" unless terminated with 90 days notice.")
    )

    doc_xml = f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document {NS_W}><w:body>{body}</w:body></w:document>'

    fn_xml = (
        f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        f'<w:footnotes {NS_W}>'
        f'<w:footnote w:type="separator" w:id="-1"><w:p><w:r><w:separator/></w:r></w:p></w:footnote>'
        f'<w:footnote w:type="continuationSeparator" w:id="0"><w:p><w:r><w:continuationSeparator/></w:r></w:p></w:footnote>'
        f'<w:footnote w:id="{fn_id1}">{fn1_body}</w:footnote>'
        f'<w:footnote w:id="{fn_id2}">{fn2_body}</w:footnote>'
        f'</w:footnotes>'
    )
    en_xml = (
        f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        f'<w:endnotes {NS_W}>'
        f'<w:endnote w:type="separator" w:id="-1"><w:p><w:r><w:separator/></w:r></w:p></w:endnote>'
        f'<w:endnote w:type="continuationSeparator" w:id="0"><w:p><w:r><w:continuationSeparator/></w:r></w:p></w:endnote>'
        f'<w:endnote w:id="{en_id1}">{en1_body}</w:endnote>'
        f'</w:endnotes>'
    )

    parts = pkg_base()
    parts['[Content_Types].xml'] = content_types(
        f'<Override PartName="/word/footnotes.xml" ContentType="{CT_FN}"/>',
        f'<Override PartName="/word/endnotes.xml" ContentType="{CT_EN}"/>',
    )
    parts['word/_rels/document.xml.rels'] = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/footnotes" Target="footnotes.xml"/>'
        '<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/endnotes" Target="endnotes.xml"/>'
        '</Relationships>'
    )
    parts['word/document.xml'] = doc_xml
    parts['word/footnotes.xml'] = fn_xml
    parts['word/endnotes.xml'] = en_xml
    return write_docx('stress-footnotes-endnotes.docx', parts)


# ─────────────────────────────────────────────────────────────────────────────
# Fixture 3: Headers + footers with page-number fields
# ─────────────────────────────────────────────────────────────────────────────
def gen_headers_footers():
    # Header: "Agreement v1.0" with tracked change to "Agreement v2.0"
    hdr_xml = (
        f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        f'<w:hdr {NS_W}>'
        f'{p(run("Agreement ") + dele(A1, "v1.0") + ins(A1, "v2.0") + run(" — CONFIDENTIAL"))}'
        f'</w:hdr>'
    )

    # Footer: page number field + tracked deletion/insertion
    ftr_xml = (
        f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        f'<w:ftr {NS_W}>'
        f'{p(dele(A2, "DRAFT — ") + run("Page ") + "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r>" + "<w:r><w:instrText xml:space=\"preserve\"> PAGE </w:instrText></w:r>" + "<w:r><w:fldChar w:fldCharType=\"end\"/></w:r>" + run(" of ") + "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r>" + "<w:r><w:instrText xml:space=\"preserve\"> NUMPAGES </w:instrText></w:r>" + "<w:r><w:fldChar w:fldCharType=\"end\"/></w:r>")}'
        f'</w:ftr>'
    )

    sectPr = (
        '<w:sectPr>'
        '<w:headerReference w:type="default" r:id="rId1" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"/>'
        '<w:footerReference w:type="default" r:id="rId2" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"/>'
        '<w:pgSz w:w="11906" w:h="16838"/>'
        '<w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720"/>'
        '</w:sectPr>'
    )

    body = (
        p(run("Article 4: Governing Law"))
        + p(run("This Agreement shall be governed by ")
            + dele(A1, "the laws of the People's Republic of China")
            + ins(A1, "English law")
            + run(" and subject to the exclusive jurisdiction of the courts of ")
            + dele(A1, "Beijing")
            + ins(A1, "England and Wales")
            + run("."))
        + p(run("Article 5: Notices"))
        + p(run("All notices shall be delivered by ")
            + dele(A2, "courier")
            + ins(A2, "electronic mail with read receipt")
            + run(" to the addresses specified in Schedule 1."))
        + sectPr
    )

    doc_xml = f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document {NS_W}><w:body>{body}</w:body></w:document>'

    parts = pkg_base()
    parts['[Content_Types].xml'] = content_types(
        f'<Override PartName="/word/header1.xml" ContentType="{CT_HDR}"/>',
        f'<Override PartName="/word/footer1.xml" ContentType="{CT_FTR}"/>',
    )
    parts['word/_rels/document.xml.rels'] = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/header" Target="header1.xml"/>'
        '<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/footer" Target="footer1.xml"/>'
        '</Relationships>'
    )
    parts['word/document.xml'] = doc_xml
    parts['word/header1.xml'] = hdr_xml
    parts['word/footer1.xml'] = ftr_xml
    return write_docx('stress-headers-footers.docx', parts)


# ─────────────────────────────────────────────────────────────────────────────
# Fixture 4: Mixed CJK + Latin + numeric in multi-level numbered clauses
# ─────────────────────────────────────────────────────────────────────────────
def gen_mixed_cjk_latin():
    # Outline numbering: Article 1 > 1.1 > 1.1.1 style
    # We simulate it with paragraph styles / indentation rather than list XML
    def clause(num, inner, indent=0):
        ppr = f'<w:pPr><w:ind w:left="{indent * 720}"/></w:pPr>' if indent else ''
        return p(run(num + " ") + inner, ppr)

    body = (
        clause("第一条", run("总则 (General Provisions)"))
        + clause("1.1", run("甲方 (Party A) shall pay ")
                 + dele(A1, "RMB 500,000 (人民币五十万元)")
                 + ins(A1, "RMB 600,000 (人民币六十万元整)")
                 + run(" within 30 days of signing."), indent=1)
        + clause("1.1.1", run("Payment method: ")
                 + dele(A2, "telegraphic transfer (电汇)")
                 + ins(A2, "bank wire transfer (银行汇款)")
                 + run(", VAT-inclusive (含增值税)."), indent=2)
        + clause("1.2", run("Late payment penalty (违约金): ")
                 + dele(A1, "0.05%")
                 + ins(A1, "0.1%")
                 + run(" per day on the overdue amount (逾期金额)."), indent=1)
        + clause("第二条", run("保密义务 (Confidentiality Obligations)"))
        + clause("2.1", run("Each party (各方) shall keep all Confidential Information (保密信息) ")
                 + dele(A2, "for 2 years (两年)")
                 + ins(A2, "for 5 years (五年)")
                 + run(" after termination."), indent=1)
        + clause("2.1.1", run("\"Confidential Information\" excludes: (a) information in the public domain (公知信息); "
                              "(b) information ")
                 + ins(A1, "independently developed (独立开发) ")
                 + run("without reference to the disclosing party's information."), indent=2)
        + clause("2.2", run("乙方 (Party B) shall not ")
                 + dele(A1, "transfer (转让) or sublicense")
                 + ins(A1, "assign (转让), sublicense, or disclose")
                 + run(" any Confidential Information to third parties (第三方)."), indent=1)
        + clause("第三条", run("适用法律和争议解决 (Governing Law and Dispute Resolution)"))
        + clause("3.1", run("This Agreement shall be governed by ")
                 + dele(A2, "PRC law (中国法律)")
                 + ins(A2, "Hong Kong law (香港法律)")
                 + run(". Disputes shall be referred to ")
                 + dele(A2, "Beijing Arbitration Commission (北仲)")
                 + ins(A2, "HKIAC (香港国际仲裁中心)")
                 + run("."), indent=1)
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
    return write_docx('stress-mixed-cjk-latin.docx', parts)


if __name__ == '__main__':
    out_dir = pathlib.Path(__file__).parent

    fixtures = {
        'stress-nested-tables.docx': gen_nested_tables(),
        'stress-footnotes-endnotes.docx': gen_footnotes_endnotes(),
        'stress-headers-footers.docx': gen_headers_footers(),
        'stress-mixed-cjk-latin.docx': gen_mixed_cjk_latin(),
    }
    for name, data in fixtures.items():
        path = out_dir / name
        path.write_bytes(data)
        print(f'Wrote {path} ({len(data)} bytes)')
