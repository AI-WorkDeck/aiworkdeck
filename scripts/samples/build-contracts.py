# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# Writes contract-zh.docx and contract-en.docx into the current directory. Copy them to
# backend/src/main/resources/samples/ and, as sample-contract-*.docx, to office-addin/assets/.
# Sample documents for a new user. All parties, people and facts are invented.
import zipfile,sys,html
W='xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"'
def p(t,style='',bold=False):
    s=f'<w:pStyle w:val="{style}"/>' if style else ''
    b='<w:rPr><w:b/></w:rPr>' if bold else ''
    return f'<w:p><w:pPr>{s}</w:pPr><w:r>{b}<w:t xml:space="preserve">{html.escape(t)}</w:t></w:r></w:p>'
def make(path,title,intro,clauses,sign,ascii_,ea,size,indent):
    body=p(title,'Title')+''.join(p(x,'Lead') for x in intro)
    for h,t in clauses:
        body+=p(h,'Clause')
        body+=''.join(p(x,'Body') for x in t)
    body+=''.join(p(x,'Lead') for x in sign)
    doc=f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document {W}><w:body>{body}<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1500" w:bottom="1440" w:left="1500" w:header="850" w:footer="850" w:gutter="0"/></w:sectPr></w:body></w:document>'
    ind=f'<w:ind w:firstLineChars="200" w:firstLine="{size*20}"/>' if indent else ''
    st=lambda i,n,ppr,rpr='':f'<w:style w:type="paragraph" w:customStyle="1" w:styleId="{i}"><w:name w:val="{n}"/><w:basedOn w:val="Normal"/><w:pPr>{ppr}</w:pPr><w:rPr>{rpr}</w:rPr></w:style>'
    styles=f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:styles {W}><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="{ascii_}" w:hAnsi="{ascii_}" w:eastAsia="{ea}" w:cs="{ascii_}"/><w:sz w:val="{size*2}"/><w:szCs w:val="{size*2}"/></w:rPr></w:rPrDefault></w:docDefaults><w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/><w:pPr><w:spacing w:line="360" w:lineRule="auto"/></w:pPr></w:style><w:style w:type="paragraph" w:styleId="Title"><w:name w:val="Title"/><w:basedOn w:val="Normal"/><w:pPr><w:spacing w:after="240"/><w:jc w:val="center"/></w:pPr><w:rPr><w:b/><w:sz w:val="36"/><w:szCs w:val="36"/></w:rPr></w:style>'+st('Lead','Sample Lead','')+st('Clause','Sample Clause','<w:keepNext/><w:spacing w:before="120"/>','<w:b/>')+st('Body','Sample Body',ind)+'</w:styles>'
    with zipfile.ZipFile(path,'w',zipfile.ZIP_DEFLATED) as z:
        def a(n,s): z.writestr(zipfile.ZipInfo(n,(2026,12,24,0,0,0)),s,zipfile.ZIP_DEFLATED)
        a('[Content_Types].xml','<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/></Types>')
        a('_rels/.rels','<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
        a('word/document.xml',doc); a('word/styles.xml',styles)
        a('word/_rels/document.xml.rels','<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>')
make('contract-zh.docx','设备采购合同',['甲方（买方）：示例科技有限公司','乙方（卖方）：样例设备有限公司','（本合同为虚构示例，不涉及任何真实的公司或个人。）'],[
('第一条 标的与价款',['乙方向甲方供应检测设备 10 台，每台人民币 80,000 元，合同总价人民币 800,000 元（含税）。']),
('第二条 付款',['甲方应于本合同签订后 3 日内向乙方支付全部合同价款。']),
('第三条 交货与验收',['乙方收到全部价款后 60 日内交货。甲方应在收货当日完成验收，当日未提出异议的，视为设备完全合格，此后甲方不得再就质量问题提出任何主张。']),
('第四条 违约责任',['乙方迟延交货的，每迟延一日按未交货部分价款的万分之一支付违约金，累计不超过 5,000 元。甲方迟延付款的，每迟延一日按合同总价的百分之一支付违约金。']),
('第五条 定金',['甲方应另行支付定金人民币 300,000 元。甲方违约的，无权要求返还定金。']),
('第六条 解除',['乙方可随时书面通知甲方解除本合同，且无需承担任何责任。甲方不得单方解除本合同。']),
('第七条 争议解决',['因本合同发生的争议，由乙方所在地人民法院管辖。'])],
['甲方（盖章）：                    乙方（盖章）：','签订日期：    年    月    日'],'Times New Roman','宋体',12,True)
make('contract-en.docx','Equipment Purchase Agreement',['Buyer: Sample Technology Ltd.','Seller: Example Equipment Ltd.','(This agreement is invented. It involves no real company or person.)'],[
('1. Goods and price',['Seller will supply 10 testing machines at USD 12,000 each, for a total price of USD 120,000.']),
('2. Payment',['Buyer will pay the full price within 3 days after signing this Agreement.']),
('3. Delivery and inspection',['Seller will deliver within 60 days after receiving full payment. Buyer must inspect the goods on the day they arrive. If Buyer does not object that day, the goods are deemed fully accepted and Buyer waives every later claim about their quality.']),
('4. Late performance',['If Seller delivers late, Seller will pay 0.01% of the price of the late goods per day, capped at USD 500. If Buyer pays late, Buyer will pay 1% of the total price per day.']),
('5. Liability',['Seller is not liable for any loss of any kind, including loss caused by its own gross negligence. Buyer’s liability is unlimited.']),
('6. Termination',['Seller may terminate this Agreement at any time by written notice and without liability. Buyer may not terminate this Agreement.']),
('7. Governing law and disputes',['This Agreement is governed by the law of the State of New York. Disputes go to the courts at Seller’s place of business.'])],
['Buyer (signature): ____________________','Seller (signature): ____________________','Date: ____________________'],'Times New Roman','Times New Roman',11,False)
