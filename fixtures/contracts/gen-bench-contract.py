# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Generate bench-contract.docx: the fixed document for the LOWA benchmark
(desktop/scripts/bench-lowa.js, dev-board#1939). A synthetic ~30-page contract:
240 clauses, 12 tables, 120 tracked changes by two authors, a heading style.
Synthetic text and names only. Deterministic: fixed content and zip timestamps.

    python3 fixtures/contracts/gen-bench-contract.py
"""
import pathlib
import zipfile

W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
AUTHORS = ['w:author="陆知微" w:date="2026-10-12T09:15:00Z"', 'w:author="顾行舟" w:date="2026-10-13T14:40:00Z"']
BODY_TEXT = ('双方应当按照本协议约定的期限、方式和标准履行各自义务；任何一方未按约定履行的，'
             '应当在收到对方书面通知之日起十五个工作日内予以纠正，并赔偿由此给对方造成的直接损失。')


def run(text):
    return f'<w:r><w:t xml:space="preserve">{text}</w:t></w:r>'


def para(inner, style=None):
    ppr = f'<w:pPr><w:pStyle w:val="{style}"/></w:pPr>' if style else ''
    return f'<w:p>{ppr}{inner}</w:p>'


parts_body = []
rev = 0
for n in range(1, 241):
    if n % 20 == 1:
        parts_body.append(para(run(f'第{(n // 20) + 1}章 合同条款'), 'Heading1'))
    inner = run(f'第{n}条 ') + run(BODY_TEXT)
    if n % 2 == 0:  # 120 tracked changes, alternating insert/delete and authors
        rev += 1
        a = AUTHORS[rev % 2]
        if rev % 2:
            inner += f'<w:ins w:id="{rev}" {a}>{run("（含补充约定）")}</w:ins>'
        else:
            inner += f'<w:del w:id="{rev}" {a}><w:r><w:delText xml:space="preserve">（原约定作废）</w:delText></w:r></w:del>'
    parts_body.append(para(inner))
    if n % 20 == 10:
        rows = ''.join('<w:tr>' + ''.join(f'<w:tc><w:tcPr><w:tcW w:w="2000" w:type="dxa"/></w:tcPr>{para(run(f"项目{r}-{c}"))}</w:tc>' for c in range(4)) + '</w:tr>' for r in range(6))
        grid = '<w:tblGrid>' + '<w:gridCol w:w="2000"/>' * 4 + '</w:tblGrid>'
        parts_body.append(f'<w:tbl><w:tblPr><w:tblW w:w="8000" w:type="dxa"/><w:tblBorders><w:insideH w:val="single" w:sz="4"/></w:tblBorders></w:tblPr>{grid}{rows}</w:tbl>')
parts_body.append('<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>')

parts = {
    '[Content_Types].xml': '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/></Types>',
    '_rels/.rels': '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>',
    'word/_rels/document.xml.rels': '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>',
    'word/styles.xml': f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:styles xmlns:w="{W}"><w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style><w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/><w:pPr><w:outlineLvl w:val="0"/></w:pPr><w:rPr><w:b/><w:sz w:val="32"/></w:rPr></w:style></w:styles>',
    'word/document.xml': f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="{W}"><w:body>{"".join(parts_body)}</w:body></w:document>',
}

out = pathlib.Path(__file__).with_name('bench-contract.docx')
with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
    for name, xml in parts.items():
        info = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
        info.compress_type = zipfile.ZIP_DEFLATED
        z.writestr(info, xml.encode('utf-8'))
print(out)
