# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Generate the four revision stress fixtures for the round-trip guard
(frontend/tests/lowa-e2e/revision-roundtrip.mjs, dev-board#1939):

  revision-stress-tables.docx   nested tables; revisions in gridSpan and vMerge cells
  revision-stress-notes.docx    revisions inside footnotes and endnotes, a tracked note reference
  revision-stress-headers.docx  revisions in default/first-page headers and footers, PAGE fields
  revision-stress-clauses.docx  multi-level numbered clauses, mixed Chinese/English, digit and percentage changes

Synthetic names and text only. Deterministic: fixed zip timestamps. The guard
holds the expected revisions and accept/reject text for each file.

    python3 fixtures/contracts/gen-revision-stress.py
"""
import pathlib
import zipfile

W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
R = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships'
A1 = 'w:author="陆知微" w:date="2026-10-12T09:15:00Z"'
A2 = 'w:author="顾行舟" w:date="2026-10-13T14:40:00Z"'
SECT = '<w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720"/>'
REL = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships/'
CT = 'application/vnd.openxmlformats-officedocument.wordprocessingml.'
_ids = iter(range(1, 1000))


def run(text, rpr=''):
    return f'<w:r>{rpr}<w:t xml:space="preserve">{text}</w:t></w:r>'


def ins(author, text):
    return f'<w:ins w:id="{next(_ids)}" {author}>{run(text)}</w:ins>'


def dele(author, text):
    return f'<w:del w:id="{next(_ids)}" {author}><w:r><w:delText xml:space="preserve">{text}</w:delText></w:r></w:del>'


def p(inner, ppr=''):
    return f'<w:p>{ppr}{inner}</w:p>'


def page_field(result='1'):
    """A complex PAGE field with a cached result."""
    return ('<w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:instrText xml:space="preserve"> PAGE </w:instrText></w:r>'
            f'<w:r><w:fldChar w:fldCharType="separate"/></w:r>{run(result)}<w:r><w:fldChar w:fldCharType="end"/></w:r>')


def write(name, document, extra_parts=None, rels=None):
    """extra_parts: {part path: (content type, xml)}; rels: [(id, type, target)] for document.xml."""
    extra_parts = extra_parts or {}
    rels = rels or []
    overrides = ''.join(f'<Override PartName="/{n}" ContentType="{ct}"/>' for n, (ct, _) in extra_parts.items())
    parts = {
        '[Content_Types].xml': '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>'
        f'<Override PartName="/word/document.xml" ContentType="{CT}document.main+xml"/>{overrides}</Types>',
        '_rels/.rels': '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>',
        'word/_rels/document.xml.rels': '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        + ''.join(f'<Relationship Id="{i}" Type="{REL}{t}" Target="{target}"/>' for i, t, target in rels) + '</Relationships>',
        'word/document.xml': f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="{W}" xmlns:r="{R}"><w:body>{document}</w:body></w:document>',
        **{n: xml for n, (_, xml) in extra_parts.items()},
    }
    out = pathlib.Path(__file__).with_name(name)
    with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
        for part, xml in parts.items():
            info = zipfile.ZipInfo(part, date_time=(2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(info, xml.encode('utf-8'))
    print(out)


# 1. Nested tables, revisions inside gridSpan / vMerge cells and inside a table nested in a merged cell.
def tc(inner, width, extra=''):
    return f'<w:tc><w:tcPr><w:tcW w:w="{width}" w:type="dxa"/>{extra}</w:tcPr>{inner}</w:tc>'


def nested(*cells):
    grid = ''.join('<w:gridCol w:w="1800"/>' for _ in cells)
    return (f'<w:tbl><w:tblPr><w:tblW w:w="{1800 * len(cells)}" w:type="dxa"/></w:tblPr><w:tblGrid>{grid}</w:tblGrid><w:tr>'
            + ''.join(tc(p(c), 1800) for c in cells) + '</w:tr></w:tbl>')


tables = ''.join([
    p(run('附件一 价款与付款安排')),
    '<w:tbl><w:tblPr><w:tblW w:w="9000" w:type="dxa"/></w:tblPr><w:tblGrid><w:gridCol w:w="3000"/><w:gridCol w:w="3000"/><w:gridCol w:w="3000"/></w:tblGrid>'
    # Row 1: a cell spanning two grid columns.
    + '<w:tr>' + tc(p(run('合同标的') + ins(A1, '及附属服务')), 6000, '<w:gridSpan w:val="2"/>') + tc(p(run('金额')), 3000) + '</w:tr>'
    # Row 2: a vertical merge starts; the middle cell holds a nested table.
    + '<w:tr>' + tc(p(run('付款安排') + dele(A2, '分期')), 3000, '<w:vMerge w:val="restart"/>')
    + tc(nested(run('首期') + ins(A1, '30%'), run('尾款') + dele(A2, '70%') + ins(A2, '65%')) + p(run('以验收为准')), 3000)
    + tc(p(run('人民币') + dele(A2, '五十') + ins(A1, '六十') + run('万元')), 3000) + '</w:tr>'
    # Row 3: the vertical merge continues; a gridSpan cell holds a nested table and its own revision.
    + '<w:tr>' + tc(p(''), 3000, '<w:vMerge/>')
    + tc(nested(run('质保金') + ins(A2, '5%'), dele(A1, '另行约定')) + p(ins(A2, '验收合格后十日内支付')), 6000, '<w:gridSpan w:val="2"/>')
    + '</w:tr></w:tbl>',
    p(run('以上金额均含税。')),
    f'<w:sectPr>{SECT}</w:sectPr>',
])
write('revision-stress-tables.docx', tables)


# 2. Revisions inside footnotes and endnotes; a tracked insertion of a note reference.
def note_ref(kind, nid):
    return f'<w:r><w:rPr><w:vertAlign w:val="superscript"/></w:rPr><w:{kind}Reference w:id="{nid}"/></w:r>'


def notes_part(kind, notes):
    sep = (f'<w:{kind} w:type="separator" w:id="-1"><w:p><w:r><w:separator/></w:r></w:p></w:{kind}>'
           f'<w:{kind} w:type="continuationSeparator" w:id="0"><w:p><w:r><w:continuationSeparator/></w:r></w:p></w:{kind}>')
    body = ''.join(f'<w:{kind} w:id="{nid}">{p(f"<w:r><w:{kind}Ref/></w:r>" + inner)}</w:{kind}>' for nid, inner in notes)
    return f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:{kind}s xmlns:w="{W}" xmlns:r="{R}">{sep}{body}</w:{kind}s>'


notes = ''.join([
    p(run('第一条 保密期限为三年') + note_ref('footnote', 1) + run('。')),
    p(run('第二条 本协议适用中华人民共和国法律') + note_ref('endnote', 1) + ins(A1, '及仲裁规则') + run('。')),
    # Word records a note added with Track Changes on as an insertion holding only the reference.
    p(run('第三条 通知以书面形式送达') + f'<w:ins w:id="{next(_ids)}" {A2}>{note_ref("footnote", 2)}</w:ins>' + run('。')),
    f'<w:sectPr>{SECT}</w:sectPr>',
])
write('revision-stress-notes.docx', notes,
      {'word/footnotes.xml': (CT + 'footnotes+xml', notes_part('footnote', [
          (1, run(' 自本协议生效之日起计算') + dele(A2, '，不可延长') + ins(A1, '，经双方书面同意可延长一次') + run('。')),
          (2, run(' 送达地址以') + ins(A2, '最新') + run('书面通知为准。')),
      ])),
       'word/endnotes.xml': (CT + 'endnotes+xml', notes_part('endnote', [
           (1, run(' 不含') + dele(A1, '香港、澳门特别行政区及台湾地区') + ins(A1, '冲突法规则') + run('。')),
       ]))},
      [('rId1', 'footnotes', 'footnotes.xml'), ('rId2', 'endnotes', 'endnotes.xml')])


# 3. Revisions in headers and footers (default and first page), with PAGE fields.
def hf(tag, inner):
    return f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:{tag} xmlns:w="{W}" xmlns:r="{R}">{p(inner)}</w:{tag}>'


headers = ''.join([
    p(run('第一条 本协议正文。') + ins(A1, '双方确认。')),
    p('<w:r><w:br w:type="page"/></w:r>' + run('第二条 第二页正文。')),
    '<w:sectPr><w:headerReference w:type="default" r:id="rId1"/><w:headerReference w:type="first" r:id="rId2"/>'
    '<w:footerReference w:type="default" r:id="rId3"/><w:footerReference w:type="first" r:id="rId4"/>'
    f'{SECT}<w:titlePg/></w:sectPr>',
])
write('revision-stress-headers.docx', headers, {
    'word/header1.xml': (CT + 'header+xml', hf('hdr', run('保密协议 Confidentiality Agreement') + dele(A2, '（初稿）') + ins(A1, '（第二稿）'))),
    'word/header2.xml': (CT + 'header+xml', hf('hdr', run('首页页眉 Cover') + ins(A2, '（草案）'))),
    # Untracked PAGE field next to a tracked insertion.
    'word/footer1.xml': (CT + 'footer+xml', hf('ftr', run('第 ') + page_field('2') + run(' 页') + ins(A1, '，仅供内部审阅'))),
    # A PAGE field that is itself part of a tracked insertion, after a tracked deletion.
    'word/footer2.xml': (CT + 'footer+xml', hf('ftr', dele(A1, '机密') + f'<w:ins w:id="{next(_ids)}" {A2}>{run("Page ")}{page_field("1")}</w:ins>')),
}, [('rId1', 'header', 'header1.xml'), ('rId2', 'header', 'header2.xml'),
    ('rId3', 'footer', 'footer1.xml'), ('rId4', 'footer', 'footer2.xml')])


# 4. Multi-level numbered clauses, mixed Chinese/English, digit and percentage changes.
def num_p(level, inner, mark=''):
    rpr = f'<w:rPr>{mark}</w:rPr>' if mark else ''
    return p(inner, f'<w:pPr><w:numPr><w:ilvl w:val="{level}"/><w:numId w:val="1"/></w:numPr>{rpr}</w:pPr>')


levels = ''.join(
    f'<w:lvl w:ilvl="{i}"><w:start w:val="1"/><w:numFmt w:val="decimal"/><w:lvlText w:val="{text}"/><w:lvlJc w:val="left"/>'
    f'<w:pPr><w:ind w:left="{420 * (i + 1)}" w:hanging="420"/></w:pPr></w:lvl>'
    for i, text in enumerate(['%1.', '%1.%2', '%1.%2.%3']))
numbering = (f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:numbering xmlns:w="{W}">'
             f'<w:abstractNum w:abstractNumId="0"><w:multiLevelType w:val="multilevel"/>{levels}</w:abstractNum>'
             '<w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num></w:numbering>')
clauses = ''.join([
    num_p(0, run('定义 Definitions')),
    num_p(1, run('“合同价款”（Contract Price）指人民币 ') + dele(A2, '1,000,000') + ins(A1, '1,200,000') + run(' 元（RMB ')
          + dele(A2, 'one million') + ins(A1, 'one million two hundred thousand') + run('）。')),
    num_p(1, run('预付款比例 Advance payment: ') + dele(A1, '30%') + ins(A1, '35%') + run('。')),
    # One digit changes inside a number: 10% -> 15%.
    num_p(2, run('逾期违约金按日 ') + dele(A2, '0.05%') + ins(A2, '0.1%') + run(' 计算，上限为合同价款的 1') + dele(A1, '0') + ins(A1, '5') + run('%。')),
    num_p(2, run('Payment within ') + dele(A2, '30') + ins(A2, '45') + run(' days（') + dele(A2, '三十') + ins(A2, '四十五') + run('日）。')),
    num_p(0, run('付款 Payment')),
    # An inserted numbered clause (paragraph mark tracked too).
    num_p(1, ins(A1, '增值税税率为 6%（VAT 6%）。'), f'<w:ins w:id="{next(_ids)}" {A1}/>'),
    # A deleted numbered clause, paragraph mark included.
    num_p(1, dele(A2, '本款删除 This sub-clause is deleted.'), f'<w:del w:id="{next(_ids)}" {A2}/>'),
    num_p(1, run('发票 Invoice: 收款后 ') + dele(A1, '7') + ins(A1, '5') + run(' 个工作日内开具。')),
    f'<w:sectPr>{SECT}</w:sectPr>',
])
write('revision-stress-clauses.docx', clauses,
      {'word/numbering.xml': (CT + 'numbering+xml', numbering)},
      [('rId1', 'numbering', 'numbering.xml')])
