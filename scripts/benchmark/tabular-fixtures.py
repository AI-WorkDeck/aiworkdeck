# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Deterministic fictional M&A room; stdlib only, no customer data or network."""
import hashlib
import json
from pathlib import Path
import sys
import textwrap
from xml.sax.saxutils import escape
import zipfile

root = Path(sys.argv[1]).resolve()
root.mkdir(parents=True, exist_ok=True)
manifest = []

def archive(path, parts):
    with zipfile.ZipFile(path, 'w', zipfile.ZIP_DEFLATED) as out:
        for name, body in sorted(parts.items()):
            info = zipfile.ZipInfo(name, (2026, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            out.writestr(info, body.encode())

def docx(path, paragraphs):
    archive(path, {
        '[Content_Types].xml': '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>',
        '_rels/.rels': '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="r1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>',
        'word/document.xml': '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>' + ''.join('<w:p><w:r><w:t xml:space="preserve">' + escape(p) + '</w:t></w:r></w:p>' for p in paragraphs) + '</w:body></w:document>'})

def xlsx(path, paragraphs):
    archive(path, {
        '[Content_Types].xml': '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>',
        '_rels/.rels': '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="r1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>',
        'xl/workbook.xml': '<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Terms" sheetId="1" r:id="r1"/></sheets></workbook>',
        'xl/_rels/workbook.xml.rels': '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="r1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>',
        'xl/worksheets/sheet1.xml': '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>' + ''.join(f'<row r="{i}"><c r="A{i}" t="inlineStr"><is><t>{escape(p)}</t></is></c></row>' for i, p in enumerate(paragraphs, 1)) + '</sheetData></worksheet>'})

def pdf(path, paragraphs, scan=False):
    # English text uses a standard font; scan traps contain a raster image with no text layer.
    lines = [line for p in paragraphs for line in textwrap.wrap(p, 85)]
    stream = ('BT /F1 10 Tf 40 800 Td 13 TL ' + ' '.join('(' + line.replace('\\', '\\\\').replace('(', '\\(').replace(')', '\\)') + ') Tj T*' for line in lines) + ' ET').encode('ascii')
    if scan:
        stream = b'q 300 0 0 300 50 400 cm /Im1 Do Q'
    objs = [b'<< /Type /Catalog /Pages 2 0 R >>', b'<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
            b'<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R >> /XObject << /Im1 6 0 R >> >> /Contents 5 0 R >>',
            b'<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>', b'<< /Length ' + str(len(stream)).encode() + b' >>\nstream\n' + stream + b'\nendstream',
            b'<< /Type /XObject /Subtype /Image /Width 8 /Height 8 /ColorSpace /DeviceGray /BitsPerComponent 1 /Length 8 >>\nstream\n' + bytes([170, 85] * 4) + b'\nendstream']
    body = bytearray(b'%PDF-1.4\n'); offsets = [0]
    for i, obj in enumerate(objs, 1):
        offsets.append(len(body)); body.extend(f'{i} 0 obj\n'.encode() + obj + b'\nendobj\n')
    xref = len(body)
    body.extend(f'xref\n0 {len(objs)+1}\n0000000000 65535 f \n'.encode())
    for offset in offsets[1:]: body.extend(f'{offset:010d} 00000 n \n'.encode())
    body.extend(f'trailer << /Size {len(objs)+1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n'.encode())
    path.write_bytes(body)

def save(index, ext, paragraphs, trap=None, long=False, scan=False):
    name = f'{index:03d}-fictional-{ext}.{ext}'
    path = root / name
    if trap == 'corrupt': path.write_bytes(b'PK\x03\x04' + bytes(range(32)) + b'\x00' * 60)
    elif trap == 'empty_xlsx': path.write_bytes(b'')
    elif ext == 'pdf': pdf(path, paragraphs, scan)
    elif ext == 'docx': docx(path, paragraphs)
    else: xlsx(path, paragraphs)
    manifest.append({'name': name, 'format': ext, 'trap': trap, 'long': long, 'characters': sum(map(len, paragraphs)), 'sha256': hashlib.sha256(path.read_bytes()).hexdigest()})

for i in range(485):
    ext = 'docx' if i < 165 else 'pdf' if i < 325 else 'xlsx'
    zh = ext != 'pdf' and i % 2 == 0
    if zh:
        p = [f'虚构并购数据室 — 合同 {i:03d}。本文件仅供软件测试，交易方均不存在。', f'甲方：模拟星辰科技{i}有限公司；乙方：模拟北辰供应商{i}有限公司。',
             '第一条 服务范围：乙方为甲方提供设备维护及零件供应，每季度提交报告，未经批准不得转包。',
             f'第二条 价款：服务费为人民币{100000 + i * 100}元，验收后30日内付款；税费由各自依法承担。',
             '第三条 保密：商业秘密仅用于履行本合同，保密义务在合同终止后持续三年。',
             '第四条 控制权变更：任何一方的控制权发生变更，应事先取得另一方书面同意。' if i % 3 else '第四条 转让：合同权利转让须经同意；本合同未约定控制权变更。',
             '第五条 适用法律：本合同受中华人民共和国法律管辖。',
             '第六条 争议：双方先协商，协商不成提交模拟仲裁机构。第七条 通知应以书面形式发送。第八条 本合同自双方签字起生效，有效期二十四个月。']
    else:
        p = [f'Fictional M&A data room: agreement {i:03d}. All entities are invented for software testing.',
             f'Parties: Fictional Aurora Technologies {i} Ltd and Fictional Borealis Supplier {i} Ltd.',
             '1. Scope. The supplier provides equipment maintenance and replacement parts. Quarterly reports and prior approval for subcontracting are required.',
             f'2. Fees. The service fee is USD {20000+i*20}, payable thirty days after acceptance. Each party bears its own taxes.',
             '3. Confidentiality. Trade secrets may only be used to perform this agreement. The duty survives termination for three years.',
             '4. Change of control. A change of control of either party requires prior written consent of the other party.' if i % 3 else '4. Assignment. Assignment of contractual rights requires consent. This agreement has no change-of-control provision.',
             '5. Governing law. This agreement is governed by the laws of Singapore.' if i % 2 else '5. Governing law. This agreement is governed by the laws of England and Wales.',
             '6. Disputes. The parties shall first negotiate in good faith. Unresolved disputes go to fictional arbitration. Notices must be in writing. The term is twenty-four months from signature.']
    save(i, ext, p)
for i in range(485, 490):
    p = [f'Fictional long framework contract {i}. All parties and transactions are invented.']
    p += [f'Schedule {n}: Supplier shall maintain the fictional equipment, document inspection dates, keep replacement components available and provide monthly training records. This schedule does not change the general terms.' for n in range(270)]
    p += ['Final clause: A change of control requires prior written consent. This contract is governed by the laws of Singapore.']
    assert sum(map(len, p)) > 50000
    save(i, 'docx', p, long=True)
for i in range(490, 500):
    trap = 'scan' if i < 493 else 'empty_pdf' if i < 496 else 'corrupt' if i < 498 else 'empty_xlsx'
    ext = 'pdf' if i < 496 else 'docx' if i < 498 else 'xlsx'
    save(i, ext, [], trap=trap, scan=trap == 'scan')
assert len(manifest) == 500
(root.parent / 'fixtures-manifest.json').write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + '\n')
print(json.dumps({'files': len(manifest), 'traps': 10, 'long': 5, 'bytes': sum(p.stat().st_size for p in root.iterdir())}))
