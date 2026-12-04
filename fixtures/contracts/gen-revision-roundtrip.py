# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Generate revision-roundtrip.docx: a synthetic Word-style file with every
tracked-change shape the round-trip guards check (dev-board#1939).

Insertions and deletions by two authors, a deletion inside another author's
insertion, a formatting change (w:rPrChange), a paragraph-property change
(w:pPrChange), an inserted paragraph mark, revisions in table cells, and a
comment, a move and an inserted table row. Synthetic names only. Deterministic: fixed zip timestamps.

    python3 fixtures/contracts/gen-revision-roundtrip.py
"""
import pathlib
import zipfile

W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
A1 = 'w:author="陆知微" w:date="2026-10-12T09:15:00Z"'
A2 = 'w:author="顾行舟" w:date="2026-10-13T14:40:00Z"'
_ids = iter(range(1, 1000))


def run(text, rpr=''):
    return f'<w:r>{rpr}<w:t xml:space="preserve">{text}</w:t></w:r>'


def ins(author, text):
    return f'<w:ins w:id="{next(_ids)}" {author}>{run(text)}</w:ins>'


def dele(author, text):
    return f'<w:del w:id="{next(_ids)}" {author}><w:r><w:delText xml:space="preserve">{text}</w:delText></w:r></w:del>'


def p(inner, ppr=''):
    return f'<w:p>{ppr}{inner}</w:p>'


def cell(inner):
    return f'<w:tc><w:tcPr><w:tcW w:w="4000" w:type="dxa"/></w:tcPr>{p(inner)}</w:tc>'


body = ''.join([
    p(run('第一条 甲方应于') + ins(A1, '三十日') + dele(A2, '六十日') + run('内支付服务费。')),
    # Formatting change: the run became bold; the old run properties were empty.
    p(run('第二条 ') + run('保密义务不因本协议终止而失效', f'<w:rPr><w:b/><w:rPrChange w:id="{next(_ids)}" {A1}><w:rPr/></w:rPrChange></w:rPr>') + run('。')),
    # Paragraph-property change: centred, previously left-aligned.
    p(run('第三条 争议解决'), f'<w:pPr><w:jc w:val="center"/><w:pPrChange w:id="{next(_ids)}" {A2}><w:pPr/></w:pPrChange></w:pPr>'),
    # Inserted paragraph (paragraph mark tracked as an insertion).
    p(ins(A2, '第四条 新增的通知条款。'), f'<w:pPr><w:rPr><w:ins w:id="{next(_ids)}" {A2}/></w:rPr></w:pPr>'),
    # A deletion by one author over another author's pending insertion.
    p(run('第五条 ') + f'<w:ins w:id="{next(_ids)}" {A1}><w:del w:id="{next(_ids)}" {A2}><w:r><w:delText xml:space="preserve">临时插入后又被删除</w:delText></w:r></w:del></w:ins>' + run('违约金以实际损失为限。')),
    # A comment on plain text.
    p(run('第六条 ') + '<w:commentRangeStart w:id="0"/>' + run('付款账户以书面通知为准') + '<w:commentRangeEnd w:id="0"/>'
      + '<w:r><w:commentReference w:id="0"/></w:r>' + run('。')),
    # A moved sentence (Word "move" tracking): moveFrom in one paragraph, moveTo in another.
    p(run('第八条 ') + f'<w:moveFromRangeStart w:id="{next(_ids)}" {A1} w:name="move1"/><w:moveFrom w:id="{next(_ids)}" {A1}>{run("本条可单独转让。")}</w:moveFrom><w:moveFromRangeEnd w:id="{next(_ids) - 2}"/>'),
    p(run('第九条 ') + f'<w:moveToRangeStart w:id="{next(_ids)}" {A1} w:name="move1"/><w:moveTo w:id="{next(_ids)}" {A1}>{run("本条可单独转让。")}</w:moveTo><w:moveToRangeEnd w:id="{next(_ids) - 2}"/>'),
    '<w:tbl><w:tblPr><w:tblW w:w="8000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="4000"/><w:gridCol w:w="4000"/></w:tblGrid>'
    + '<w:tr>' + cell(run('服务费') + ins(A1, '（含税）')) + cell(run('人民币') + dele(A2, '十') + run('万元')) + '</w:tr>'
    # An inserted table row.
    + f'<w:tr><w:trPr><w:ins w:id="{next(_ids)}" {A2}/></w:trPr>' + cell(ins(A2, '差旅费')) + cell(ins(A2, '按实报销')) + '</w:tr></w:tbl>',
    p(run('第七条 本协议自双方签署之日起生效。')),
    '<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>',
])

parts = {
    '[Content_Types].xml': '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/comments.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.comments+xml"/></Types>',
    '_rels/.rels': '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>',
    'word/_rels/document.xml.rels': '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/comments" Target="comments.xml"/></Relationships>',
    'word/document.xml': f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="{W}"><w:body>{body}</w:body></w:document>',
    'word/comments.xml': f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:comments xmlns:w="{W}"><w:comment w:id="0" {A1} w:initials="陆"><w:p>{run("请核对付款账户是否为基本户")}</w:p></w:comment></w:comments>',
}

out = pathlib.Path(__file__).with_name('revision-roundtrip.docx')
with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
    for name, xml in parts.items():
        info = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
        info.compress_type = zipfile.ZIP_DEFLATED
        z.writestr(info, xml.encode('utf-8'))
print(out)
