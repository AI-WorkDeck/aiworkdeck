# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""生成 model-matrix 用的虚构 docx 夹具（无第三方依赖）。用法：python3 make_fixtures.py"""
import os, zipfile
from xml.sax.saxutils import escape

HERE = os.path.dirname(os.path.abspath(__file__))
NS = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"'
CT = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
      '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
      '<Default Extension="xml" ContentType="application/xml"/>'
      '<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
RELS = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')

def run(t): return f'<w:r><w:t xml:space="preserve">{escape(t)}</w:t></w:r>'
def para(*parts): return '<w:p>' + ''.join(parts) + '</w:p>'
def p(t): return para(run(t))
def ins(i, t): return f'<w:ins w:id="{i}" w:author="对方律师" w:date="2026-01-10T09:00:00Z"><w:r><w:t xml:space="preserve">{escape(t)}</w:t></w:r></w:ins>'
def dele(i, t): return f'<w:del w:id="{i}" w:author="对方律师" w:date="2026-01-10T09:00:00Z"><w:r><w:delText xml:space="preserve">{escape(t)}</w:delText></w:r></w:del>'

def write(name, body):
    doc = f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document {NS}><w:body>{body}</w:body></w:document>'
    with zipfile.ZipFile(os.path.join(HERE, name), 'w', zipfile.ZIP_DEFLATED) as z:
        z.writestr('[Content_Types].xml', CT); z.writestr('_rels/.rels', RELS); z.writestr('word/document.xml', doc)

head = [p('设备购销合同（虚构示范）'), p('甲方：示范精密制造有限公司；乙方：样例智能设备有限公司。')]
clauses = [
    p('第一条 标的：乙方向甲方出售传感器 1000 台，总价 800000 元。'),
    p('第二条 质量：按乙方产品说明书及国家标准执行。'),
    p('第三条 交付：甲方应在收到货物后 7 日内验收，甲方逾期验收视为合格；甲方不得无故拒收。'),
    p('第四条 违约金：任一方违约，应按合同总价的 50% 向守约方支付违约金。'),
    p('第五条 争议解决：因本合同引起的争议，提交示范仲裁委员会仲裁。'),
]
write('contract.docx', ''.join(head + clauses))
write('contract-draft.docx', ''.join(head + clauses))
write('contract-tracked.docx', ''.join(head + clauses[:2] + [
    para(run('第三条 交付：甲方应在收到货物后 '), dele(1, '7'), ins(2, '15'), run(' 日内验收。')),
    para(run('第四条 违约金：'), ins(3, '违约方应按合同总价的 20% 支付违约金。'))] + clauses[4:]))
write('mention-zhangsan.docx', ''.join([p('沟通记录（虚构）'), p('2026年1月5日，张三致电乙方，称货物到货时间延迟。'), p('乙方回复将在三日内补发。')]))
write('plain-notes.docx', ''.join([p('会议纪要（虚构）'), p('讨论了交付节奏与付款进度，未形成新的结论。')]))

# ---- V4 合并工具句子用的夹具 ----
# 带一条批注的合同：批注 id=0，作者「对方律师」，挂在第四条上
W_NS = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
CT_COMMENTS = CT.replace('</Types>', '<Override PartName="/word/comments.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.comments+xml"/></Types>')
RELS_DOC_COMMENTS = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
                     '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/comments" Target="comments.xml"/></Relationships>')
COMMENTS_XML = (f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:comments xmlns:w="{W_NS}">'
                '<w:comment w:id="0" w:author="对方律师" w:date="2026-01-10T09:00:00Z" w:initials="DF"><w:p><w:r><w:t>违约金比例偏高，请考虑调整。</w:t></w:r></w:p></w:comment></w:comments>')
body = ''.join(head + clauses[:3] + [
    para('<w:commentRangeStart w:id="0"/>', run('第四条 违约金：任一方违约，应按合同总价的 50% 向守约方支付违约金。'),
         '<w:commentRangeEnd w:id="0"/>', '<w:r><w:commentReference w:id="0"/></w:r>')] + clauses[4:])
with zipfile.ZipFile(os.path.join(HERE, 'contract-commented.docx'), 'w', zipfile.ZIP_DEFLATED) as z:
    z.writestr('[Content_Types].xml', CT_COMMENTS); z.writestr('_rels/.rels', RELS)
    z.writestr('word/_rels/document.xml.rels', RELS_DOC_COMMENTS); z.writestr('word/comments.xml', COMMENTS_XML)
    z.writestr('word/document.xml', f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document {NS}><w:body>{body}</w:body></w:document>')

# 带一张价目表的合同
def cell(t): return f'<w:tc><w:p>{run(t)}</w:p></w:tc>'
def row(*cs): return '<w:tr>' + ''.join(cell(c) for c in cs) + '</w:tr>'
table = ('<w:tbl><w:tblPr><w:tblW w:w="0" w:type="auto"/></w:tblPr><w:tblGrid><w:gridCol w:w="3000"/><w:gridCol w:w="3000"/><w:gridCol w:w="3000"/></w:tblGrid>'
         + row('品名', '数量', '单价') + row('传感器', '1000', '800') + row('网关', '50', '2400') + '</w:tbl>')
write('contract-table.docx', ''.join(head + clauses[:1] + [p('价目表：'), table, p('')] + clauses[1:]))

# 空白文档：在当前打开的空文档里起草（dev-board#2255 rc3：流式写出带表格的文书再回读核对）
write('blank.docx', p(''))

# 24 页的虚构卷宗 PDF（纯标准库手写，每页一行文字，页码可辨）
def make_pdf(path, pages):
    objs = []
    objs.append('<< /Type /Catalog /Pages 2 0 R >>')
    kids = ' '.join(f'{3 + i * 2} 0 R' for i in range(pages))
    objs.append(f'<< /Type /Pages /Kids [{kids}] /Count {pages} >>')
    for i in range(pages):
        objs.append(f'<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents {4 + i * 2} 0 R /Resources << /Font << /F1 {3 + pages * 2} 0 R >> >> >>')
        stream = f'BT /F1 24 Tf 72 700 Td (Dossier page {i + 1}) Tj ET'
        objs.append(f'<< /Length {len(stream)} >>\nstream\n{stream}\nendstream')
    objs.append('<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>')
    out = bytearray(b'%PDF-1.4\n'); offsets = []
    for n, o in enumerate(objs, 1):
        offsets.append(len(out)); out += f'{n} 0 obj\n{o}\nendobj\n'.encode('latin-1')
    xref = len(out)
    out += f'xref\n0 {len(objs) + 1}\n0000000000 65535 f \n'.encode()
    for off in offsets: out += f'{off:010d} 00000 n \n'.encode()
    out += f'trailer\n<< /Size {len(objs) + 1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n'.encode()
    open(path, 'wb').write(out)
make_pdf(os.path.join(HERE, 'dossier-24p.pdf'), 24)

# ---- V7 D1 比对句子用的夹具：同一份合同的两个版本，已知差异三处 + 一处仅空白差异（不应报） ----
# v1 -> v2：第三条付款期限 10 日改 15 日；第五条违约金 10% 改 20%；新增第七条保密；第二条只差空白。
cmp_head = [p('股权转让协议（虚构示范）'), p('甲方：示范投资有限公司；乙方：样例资本有限公司。')]
cmp_v1 = [
    p('第一条 标的：甲方将其持有的目标公司 30% 股权转让给乙方。'),
    p('第二条 价款：转让价款为人民币 1000 万元。'),
    p('第三条 付款：乙方应于合同签订之日起 10 日内一次性支付全部转让价款。'),
    p('第四条 交割：甲方应在收到全部价款后 5 个工作日内办理股权变更登记。'),
    p('第五条 违约责任：任何一方违约的，应向守约方支付违约金，违约金为转让价款的 10%。'),
    p('第六条 争议解决：因本协议引起的争议，提交示范仲裁委员会仲裁。'),
]
cmp_v2 = [
    p('第一条 标的：甲方将其持有的目标公司 30% 股权转让给乙方。'),
    p('第二条　价款：转让价款为人民币  1000 万元。'),
    p('第三条 付款：乙方应于合同签订之日起 15 日内一次性支付全部转让价款。'),
    p('第四条 交割：甲方应在收到全部价款后 5 个工作日内办理股权变更登记。'),
    p('第五条 违约责任：任何一方违约的，应向守约方支付违约金，违约金为转让价款的 20%。'),
    p('第六条 争议解决：因本协议引起的争议，提交示范仲裁委员会仲裁。'),
    p('第七条 保密：双方应对本协议内容及交易信息严格保密，未经对方同意不得向第三方披露。'),
]
write('compare-v1.docx', ''.join(cmp_head + cmp_v1))
write('compare-v2.docx', ''.join(cmp_head + cmp_v2))

# ---- gate-35 句子用的夹具 ----
# 法律意见书（虚构）：引用了两处法条，第二处故意张冠李戴——民法典第 1082 条是离婚限制条款，与违约金调整无关（应为第 585 条）
write('opinion.docx', ''.join([
    p('关于设备购销合同违约金条款的法律意见书（虚构示范）'),
    p('一、事实概要：示范精密制造有限公司（甲方）与样例智能设备有限公司（乙方）约定，任一方违约应按合同总价的 50% 支付违约金。'),
    p('二、法律依据一：依据《中华人民共和国民法典》第五百零九条，当事人应当按照约定全面履行自己的义务。'),
    p('三、法律依据二：依据《中华人民共和国民法典》第一千零八十二条，约定的违约金过分高于造成的损失的，人民法院可以根据当事人的请求予以适当减少。'),
    p('四、结论：建议甲方请求法院将违约金调整至不超过实际损失的 130%。'),
]))

# ---- tasks-10（P6 多步任务集）用的夹具：三份虚构合同，违约金约定各不相同（t04 违约金对比表） ----
write('penalty-east.docx', ''.join([
    p('设备采购合同（虚构示范）'),
    p('甲方：示范精密制造有限公司；乙方：样例华东电子有限公司。合同总价 600000 元。'),
    p('第六条 违约责任：乙方逾期交货的，每逾期一日按合同总价的 0.5% 向甲方支付违约金，累计不超过合同总价的 10%。'),
]))
write('penalty-south.docx', ''.join([
    p('软件服务合同（虚构示范）'),
    p('甲方：示范精密制造有限公司；乙方：样例华南软件有限公司。服务费 300000 元。'),
    p('第八条 违约责任：任一方违反本合同约定的，应按服务费总额的 20% 一次性向守约方支付违约金。'),
]))
write('penalty-north.docx', ''.join([
    p('厂房租赁合同（虚构示范）'),
    p('出租方：样例华北物业有限公司；承租方：示范精密制造有限公司。年租金 1200000 元。'),
    p('第九条 违约责任：承租方逾期支付租金的，按未付租金每日万分之五向出租方支付违约金。'),
]))

# ---- gap P5 写后核对句子（tasks-10 v01/v02）用的夹具：九条的买卖合同，第二条有付款期限，第六条后还有三条（插条款要顺延编号） ----
write('contract-long.docx', ''.join([
    p('设备买卖合同（虚构示范）'),
    p('甲方：示范精密制造有限公司；乙方：样例智能设备有限公司。'),
    p('第一条 标的：乙方向甲方出售数控机床 2 台，总价 1200000 元。'),
    p('第二条 付款：甲方应在收到乙方开具的增值税专用发票后 30 日内支付全部货款。'),
    p('第三条 交付：乙方应于 2026 年 12 月 31 日前将设备运至甲方指定厂房。'),
    p('第四条 验收：甲方应在设备安装调试完毕后 10 日内组织验收。'),
    p('第五条 质量保证：质保期为验收合格之日起 12 个月。'),
    p('第六条 违约责任：乙方逾期交货的，每逾期一日按合同总价的 0.1% 向甲方支付违约金。'),
    p('第七条 保密：双方对因履行本合同知悉的对方商业秘密负有保密义务。'),
    p('第八条 争议解决：因本合同引起的争议，提交示范仲裁委员会仲裁。'),
    p('第九条 其他：本合同一式两份，双方各执一份，自双方签字盖章之日起生效。'),
    p('甲方（盖章）：                乙方（盖章）：'),
]))

# ---- robustness-20（lane D 代理稳健性巡检）用的夹具 ----
# 50 页英文庭审卷宗（虚构）：每页一段正文；关键事实落在固定页码，摘要句据此判分。
def make_text_pdf(path, pages_text):
    objs = ['<< /Type /Catalog /Pages 2 0 R >>']
    n = len(pages_text)
    kids = ' '.join(f'{3 + i * 2} 0 R' for i in range(n))
    objs.append(f'<< /Type /Pages /Kids [{kids}] /Count {n} >>')
    for i, lines in enumerate(pages_text):
        objs.append(f'<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents {4 + i * 2} 0 R /Resources << /Font << /F1 {3 + n * 2} 0 R >> >> >>')
        esc = lambda t: t.replace('\\', '\\\\').replace('(', '\\(').replace(')', '\\)')
        body = ' '.join(f'({esc(t)}) Tj 0 -16 Td' for t in lines)
        stream = f'BT /F1 11 Tf 60 780 Td {body} ET'
        objs.append(f'<< /Length {len(stream)} >>\nstream\n{stream}\nendstream')
    objs.append('<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>')
    out = bytearray(b'%PDF-1.4\n'); offsets = []
    for k, o in enumerate(objs, 1):
        offsets.append(len(out)); out += f'{k} 0 obj\n{o}\nendobj\n'.encode('latin-1')
    xref = len(out)
    out += f'xref\n0 {len(objs) + 1}\n0000000000 65535 f \n'.encode()
    for off in offsets: out += f'{off:010d} 00000 n \n'.encode()
    out += f'trailer\n<< /Size {len(objs) + 1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n'.encode()
    open(path, 'wb').write(out)

FACTS = {
    3: ['Claimant: Northwind Components Pte. Ltd. (Singapore). Respondent: Harbor Machinery Co., Ltd. (Shanghai).'],
    7: ['The Supply Agreement was signed on 14 March 2025 for 40 CNC milling units.'],
    12: ['Clause 9.2 fixes delivery no later than 30 September 2025, Incoterms CIF Singapore.'],
    23: ['The last units were delivered on 10 November 2025, 41 days after the agreed date.'],
    31: ['Respondent invoked force majeure citing a port closure; the notice was sent only on 2 December 2025.'],
    38: ['Claimant claims liquidated damages of USD 1,250,000 and lost profits of USD 480,000.'],
    44: ['Clause 17 caps liquidated damages at 10% of the contract price of USD 9,800,000.'],
    46: ['Seat of arbitration: Singapore. Rules: SIAC Rules 2025. Tribunal of three arbitrators.'],
}
pages = []
for i in range(1, 51):
    lines = [f'HEARING BUNDLE - Northwind v. Harbor (fictional) - page {i} of 50', '']
    lines += FACTS.get(i, [])
    lines += [f'Exhibit C-{i}: correspondence and records filed by the parties, paragraph {i}.{k}.' for k in range(1, 9)]
    pages.append(lines)
make_text_pdf(os.path.join(HERE, 'dossier-50p.pdf'), pages)

# 120 条的长合同（约 60 页）：第 47 条与第 98 条的责任上限相互矛盾（100% 对 30%），长文档定位与修改句据此判分。
huge = [p('总承包合同（虚构示范，长文档）'), p('发包人：示范城建投资有限公司；承包人：样例建设工程有限公司。')]
for k in range(1, 121):
    if k == 47:
        huge.append(p('第四十七条 责任上限：承包人在本合同项下的赔偿责任总额以合同总价的 100% 为限。'))
    elif k == 98:
        huge.append(p('第九十八条 责任限制：除故意或重大过失外，承包人的赔偿责任总额不超过合同总价的 30%。'))
    elif k == 63:
        huge.append(p('第六十三条 工期：承包人应于开工之日起 540 日内完成全部工程并通过竣工验收。'))
    else:
        huge.append(p(f'第{k}条 一般约定：双方应按照诚实信用原则履行本条约定的义务，本条所称事项以附件{k}所列为准，'
                      f'任何一方未经对方书面同意不得变更本条内容，变更应以书面补充协议形式作出并经双方签章确认。'
                      f'本条项下的通知应以书面形式送达合同首页所载地址，送达时间以签收之日为准；一方地址变更的，应于变更后三日内书面通知对方。'
                      f'双方确认已就本条内容进行充分协商，对条款含义不存在误解，本条与附件{k}不一致的，以本条为准。'))
write('contract-huge.docx', ''.join(huge))

# 损坏的 .docx（不是 zip）：工具失败句用，模型/产品应如实说明打不开，不得卡住或吐异常原文
open(os.path.join(HERE, 'corrupt.docx'), 'wb').write(b'PK\x03\x04' + bytes((i * 37) % 251 for i in range(4096)))

# English supply agreement with four parties (QA N8 Charts sentence, dev-board#2053): the en-US UI must get
# English confirm questions. All-English source, so any CJK in the reply is a translation miss.
write('supply-agreement-en.docx', ''.join([
    p('SUPPLY AGREEMENT (fictitious sample)'),
    p('Buyer: Northwind Precision Manufacturing Ltd. Seller: Bluestone Smart Devices Co. Guarantor: Harbor Capital Holdings Inc., parent company of the Seller. Logistics agent: Swift Freight Services LLC, appointed by the Seller.'),
    p('1. Subject matter: the Seller sells 1,000 sensors to the Buyer for a total price of USD 120,000.'),
    p('2. Delivery: the Seller delivers through Swift Freight Services LLC by 15 March 2026; the Buyer inspects within 7 days of receipt.'),
    p('3. Guarantee: Harbor Capital Holdings Inc. guarantees the Seller\'s obligations up to USD 60,000.'),
    p('4. Penalty: a party in breach pays 20% of the total price to the other party.'),
    p('5. Disputes: any dispute is submitted to arbitration under the rules of the Sample Arbitration Centre.'),
]))

# 虚构采购合同纠纷起诉状（dev-board#2152，事实时间轴真模型句 charts-timeline-en）：十个带日期的事件，走时间轴大师管线。
# 刻意不含「全部」和任何风格名（奇川/歸藏/白描）：回复里出现它们只能是模型或管线漏出的，不是引用材料。
write('purchase-dispute-complaint.docx', ''.join([
    p('民事起诉状（虚构示范）'),
    p('原告：示范精密制造有限公司。被告：样例原料供应有限公司。'),
    p('事实与理由：'),
    p('2023年3月8日，原告与被告签订《原材料采购合同》，约定被告分三批供应钢材，合同总价1500000元，原告在每批货物验收合格后30日内付款。'),
    p('2023年4月2日，被告交付第一批钢材，原告当日验收合格。'),
    p('2023年4月28日，原告支付第一批货款500000元。'),
    p('2023年6月15日，被告交付第二批钢材，原告验收时发现其中部分钢材硬度不达标，当日书面通知被告。'),
    p('2023年6月20日，双方现场复检，确认第二批中有200吨不合格，被告承诺十日内更换。'),
    p('2023年7月10日，被告仍未更换不合格钢材，原告发函催告。'),
    p('2023年8月5日，被告交付第三批钢材，原告验收合格。'),
    p('2023年9月1日，原告支付第三批货款500000元，并书面通知被告暂缓支付第二批货款，待更换完成后再付。'),
    p('2023年11月18日，被告来函要求原告支付第二批货款，并拒绝更换不合格钢材。'),
    p('2024年1月9日，原告委托律师向被告发送律师函，要求更换不合格钢材并赔偿停工损失180000元，被告至今未予答复。'),
]))
