#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Regenerate demo/seed/<lang>/*.docx (all fictional). Output is deterministic; the files are committed.

  python3 demo/tools/make-seed-docx.py

zh: derived from fixtures/evidence-demo-1076 (the #1076 evidence demo).
en: a synthetic US-Asia equipment supply dispute written for the demo (template styles borrowed from the zh contract).
Per language it writes: 4 case documents, the AI redline proposal (3 pending tracked changes), the AI report with
evidence hyperlinks, and the two diverging contract versions for the merge step. The story (names, quotes, titles) is
in demo/seed/<lang>/story.json, which seed.mjs and the smoke test read.
"""
import re, zipfile, pathlib, html, json, shutil

ROOT = pathlib.Path(__file__).resolve().parents[2]
FIX = ROOT / "fixtures/evidence-demo-1076"
SRC = FIX / "01-购销合同.docx"  # template parts for both languages
AUTHOR = "AI WorkDeck"  # the name the real AI signs its redlines with (frontend AI_AUTHOR)
DATE = "2026-04-20T09:00:00Z"
_rev = [100]
RPR = ""


def rid():
    _rev[0] += 1
    return _rev[0]


def read_parts(path):
    with zipfile.ZipFile(path) as z:
        return [(i.filename, z.read(i.filename)) for i in z.infolist()]


def write_parts(path, parts):
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as z:
        for name, data in parts:
            zi = zipfile.ZipInfo(name, date_time=(2026, 4, 20, 9, 0, 0))
            zi.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(zi, data)


def para_text(p):
    return html.unescape("".join(re.findall(r"<w:t[^>]*>(.*?)</w:t>", p, re.S)))


def run(text, kind="keep"):
    t = html.escape(text, quote=False)
    if kind == "del":
        return (f'<w:del w:id="{rid()}" w:author="{AUTHOR}" w:date="{DATE}"><w:r>{RPR}'
                f'<w:delText xml:space="preserve">{t}</w:delText></w:r></w:del>')
    r = f'<w:r>{RPR}<w:t xml:space="preserve">{t}</w:t></w:r>'
    if kind == "ins":
        return f'<w:ins w:id="{rid()}" w:author="{AUTHOR}" w:date="{DATE}">{r}</w:ins>'
    return r


def find(doc, needle):
    hits = [m for m in re.finditer(r"<w:p>.*?</w:p>", doc, re.S) if needle in para_text(m.group(0))]
    assert len(hits) == 1, (needle, len(hits))
    return hits[0]


def rewrite(doc, needle, segments):
    """Replace the single paragraph containing `needle` by `segments` [(kind, text)] (tracked)."""
    m = find(doc, needle)
    old = para_text(m.group(0))
    kept = "".join(t for k, t in segments if k != "ins")
    assert kept == old, f"segments must reproduce the old text:\n{kept}\n{old}"
    ppr = re.search(r"<w:pPr>.*?</w:pPr>", m.group(0), re.S)
    new = "<w:p>" + (ppr.group(0) if ppr else "") + "".join(run(t, k) for k, t in segments) + "</w:p>"
    return doc[:m.start()] + new + doc[m.end():]


def plain(doc, needle, new_text):
    """Replace one paragraph's text (untracked)."""
    m = find(doc, needle)
    ppr = re.search(r"<w:pPr>.*?</w:pPr>", m.group(0), re.S)
    return doc[:m.start()] + "<w:p>" + (ppr.group(0) if ppr else "") + run(new_text) + "</w:p>" + doc[m.end():]


def body_doc(template_doc, paras):
    """New document.xml: template namespaces/sectPr, body made of [(style, text-or-runs)]."""
    body = re.search(r"<w:body>(.*)</w:body>", template_doc, re.S)
    sect = re.search(r"<w:sectPr.*?</w:sectPr>", body.group(1), re.S)
    out = []
    for style, content in paras:
        runs = content if content.startswith("<w:") else run(content)
        out.append(f'<w:p><w:pPr><w:pStyle w:val="{style}"/></w:pPr>{runs}</w:p>')
    return template_doc[:body.start(1)] + "".join(out) + (sect.group(0) if sect else "") + template_doc[body.end(1):]


def emit(outdir, name, doc, rels_extra=""):
    parts = []
    for n, data in read_parts(SRC):
        if n == "word/document.xml":
            data = doc.encode("utf8")
        elif n == "word/_rels/document.xml.rels" and rels_extra:
            data = data.decode("utf8").replace("</Relationships>", rels_extra + "</Relationships>").encode("utf8")
        parts.append((n, data))
    write_parts(outdir / name, parts)


def link_run(i, text):
    return (f'<w:hyperlink r:id="rIdDemoEv{i}" w:history="1"><w:r><w:rPr>{RPR_INNER}'
            f'<w:color w:val="0563C1"/><w:u w:val="single"/></w:rPr><w:t xml:space="preserve">{text}</w:t></w:r></w:hyperlink>')


def rels_for(keys):
    return "".join(
        f'<Relationship Id="rIdDemoEv{i}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink" '
        f'Target="checkba://filelink?k={k}" TargetMode="External"/>' for i, k in enumerate(keys))


TEMPLATE_DOC = read_parts(SRC)
TEMPLATE_DOC = next(d for n, d in TEMPLATE_DOC if n == "word/document.xml").decode("utf8")
RPR_INNER = ""


# ======================================= zh (the #1076 evidence demo) ===============================
def build_zh(out):
    global RPR, RPR_INNER
    RPR = '<w:rPr><w:rFonts w:hint="eastAsia"/></w:rPr>'
    RPR_INNER = '<w:rFonts w:hint="eastAsia"/>'
    for n in ["01-购销合同.docx", "02-补充协议.docx", "03-签收单.docx", "04-沟通记录.docx"]:
        shutil.copyfile(FIX / n, out / n)
    base = TEMPLATE_DOC
    emit(out, "01-购销合同-AI修订建议.docx", rewrite(rewrite(rewrite(base, "3.2 交付期限", [
        ("keep", "3.2 交付期限：乙方应于 2026 年 3 月 "), ("del", "15"), ("ins", "31"), ("keep", " 日前一次性交付全部货物。")]),
        "5.1 甲方应于", [("keep", "5.1 甲方应于验收合格后 15 日内"), ("ins", "且收到乙方开具的增值税专用发票后"), ("keep", "一次性支付合同总价。")]),
        "8.2 乙方逾期交货", [("keep", "8.2 乙方逾期交货的，"), ("ins", "自 2026 年 4 月 1 日起，"),
                           ("keep", "每逾期一日按合同总价的万分之五向甲方支付违约金，累计不超过合同总价的 10%。")]))
    emit(out, "01-购销合同-主线版.docx", plain(base, "3.2 交付期限", "3.2 交付期限：乙方应于 2026 年 3 月 31 日前一次性交付全部货物。"))
    emit(out, "01-购销合同-备选稿.docx", plain(plain(base, "3.2 交付期限", "3.2 交付期限：乙方应于 2026 年 4 月 10 日前一次性交付全部货物。"),
         "8.2 乙方逾期交货", "8.2 乙方逾期交货的，每逾期一日按合同总价的万分之八向甲方支付违约金，累计不超过合同总价的 20%。"))
    keys = ["EVID_DEMO_DELAY", "EVID_DEMO_ADMIT", "EVID_DEMO_PENALTY"]
    T = ["卖方逾期交货 18 天", "卖方自认延迟", "逾期交货违约金按日万分之五计"]
    r = lambda t: run(t)
    paras = [
        ("Heading1", "违约风险分析报告（AI 生成，纯虚构演示）"),
        ("BodyText", "合同：DEMO-2026-018《设备购销合同》及补充协议。每条结论的蓝色文字都挂着证据链接：打开工具栏「审阅」（Review）里的「来源」（Sources）页，点其中的引文，直接跳到原文。"),
        ("Heading2", "一、乙方（卖方）违约事实"),
        ("BodyText", r("1. 事实：") + link_run(0, T[0]) + r("。补充协议第二条将交付期限延至 2026 年 3 月 31 日前，签收单载明实际交付日为 2026 年 4 月 18 日。")),
        ("BodyText", r("2. 事实：") + link_run(1, T[1]) + r("。乙方 2026-04-10 邮件承认未能按补充协议约定的期限交货，并表示歉意。")),
        ("Heading2", "二、违约金"),
        ("BodyText", r("3. 依据：") + link_run(2, T[2]) + r("，适用原合同第 8.2 条（不是第 8.1 条，8.1 是买方逾期付款，为万分之三）。"
                                                      "按合同总价 800,000 元、逾期 18 天估算：800,000 × 0.05% × 18 = 7,200 元，未达 10% 上限。")),
        ("Heading2", "三、证据缺口"),
        ("BodyText", r("4. 买方是否已付全款：材料中没有支付记录（合同 5.1 只约定了付款义务），缺付款凭证，本报告不建证据链接，建议向客户补充。")),
    ]
    emit(out, "AI-违约风险分析报告.docx", body_doc(base, paras), rels_for(keys))
    story = {
        "lang": "zh",
        "project": "演示案件：买卖合同纠纷（AI WorkDeck 5 分钟演示）",
        "files": {"contract": "01-购销合同.docx", "amendment": "02-补充协议.docx", "receipt": "03-签收单.docx",
                  "correspondence": "04-沟通记录.docx", "redline": "01-购销合同-AI修订建议.docx",
                  "report": "AI-违约风险分析报告.docx", "contractMain": "01-购销合同-主线版.docx",
                  "contractDraft": "01-购销合同-备选稿.docx"},
        "links": [
            {"linkKey": keys[0], "anchorText": T[0], "sectionPath": "一", "sectionTitle": "乙方（卖方）违约事实", "targets": [
                {"file": "receipt", "quote": "签收日期 2026 年 4 月 18 日", "note": "实际交付日"},
                {"file": "amendment", "quote": "2026 年 3 月 31 日前", "note": "约定交付期限"}]},
            {"linkKey": keys[1], "anchorText": T[1], "sectionPath": "一", "sectionTitle": "乙方（卖方）违约事实", "targets": [
                {"file": "correspondence", "quote": "对此延迟我司表示歉意", "note": "2026-04-10 16:22 邮件"}]},
            {"linkKey": keys[2], "anchorText": T[2], "sectionPath": "二", "sectionTitle": "违约金", "targets": [
                {"file": "contract", "quote": "每逾期一日按合同总价的万分之五", "note": "第 8.2 条（不是 8.1）"}]},
        ],
        "receiptQuote": "签收日期 2026 年 4 月 18 日",
        "draftName": "备选稿：改交付期和违约金",
        "titles": {"base": "初始材料：4 份虚构案卷 + AI 修订建议 + AI 风险报告",
                   "draft": "备选稿：交付期限改为 4 月 10 日，违约金提到万分之八",
                   "main": "主线：交付期限按补充协议改为 3 月 31 日"},
    }
    (out / "story.json").write_text(json.dumps(story, ensure_ascii=False, indent=2) + "\n", encoding="utf8")


# ======================================= en (synthetic US-Asia supply dispute) ======================
def build_en(out):
    global RPR, RPR_INNER
    RPR = ""
    RPR_INNER = ""
    H1, H2, FP, BT = "Heading1", "Heading2", "FirstParagraph", "BodyText"
    contract = [
        (H1, "Equipment Supply Agreement (fictional demo)"),
        (FP, "Agreement No.: DEMO-2026-018"),
        (BT, "Buyer: Harborview Components Inc. (Delaware, USA)"),
        (BT, "Seller: Meridian Sensors Pte. Ltd. (Singapore)"),
        (BT, "Date: January 8, 2026"),
        (H2, "Article 1 Goods"),
        (FP, "Seller shall sell to Buyer 1,000 MX-200 industrial sensors (the “Goods”) at USD 800 per unit, for a total price of USD 800,000."),
        (H2, "Article 2 Quality"),
        (FP, "The Goods shall conform to Seller's product specification and applicable industry standards."),
        (H2, "Article 3 Delivery"),
        (FP, "3.1 Place of delivery: Buyer's designated warehouse (1 Harbor Way, Seattle, Washington)."),
        (BT, "3.2 Delivery deadline: Seller shall deliver all Goods in a single shipment no later than March 15, 2026."),
        (BT, "3.3 Buyer shall sign a delivery receipt on arrival; the date on the receipt is the actual delivery date."),
        (H2, "Article 4 Acceptance"),
        (FP, "Buyer shall complete acceptance within 7 days after receipt; absent written objection within that period, the Goods are deemed accepted."),
        (H2, "Article 5 Payment"),
        (FP, "5.1 Buyer shall pay the total price in one payment within 15 days after acceptance."),
        (BT, "5.2 Seller shall issue a commercial invoice for the full amount before payment."),
        (H2, "Article 6 Title and Risk"),
        (FP, "Title and risk of loss pass to Buyer on delivery."),
        (H2, "Article 7 Confidentiality"),
        (FP, "Each party shall keep the terms of this Agreement confidential."),
        (H2, "Article 8 Liquidated Damages"),
        (FP, "8.1 If Buyer pays late, Buyer shall pay Seller 0.03% of the unpaid amount for each day of delay."),
        (BT, "8.2 If Seller delivers late, Seller shall pay Buyer liquidated damages of 0.05% of the total price for each day of delay, capped at 10% of the total price."),
        (BT, "8.3 If liquidated damages do not cover the loss, the non-breaching party may claim further damages."),
        (H2, "Article 9 Governing Law and Disputes"),
        (FP, "This Agreement is governed by the laws of the State of New York. Disputes shall be resolved by arbitration administered by the Singapore International Arbitration Centre (SIAC) in Singapore."),
        (H2, "Article 10 General"),
        (FP, "This Agreement is executed in two counterparts and takes effect when signed by both parties."),
        (BT, "Buyer: Harborview Components Inc."),
        (BT, "Seller: Meridian Sensors Pte. Ltd."),
    ]
    amendment = [
        (H1, "Amendment No. 1 (fictional demo)"),
        (FP, "Related agreement: DEMO-2026-018, Equipment Supply Agreement"),
        (BT, "Date: March 10, 2026"),
        (BT, "Because of upstream chip supply delays, the parties agree as follows:"),
        (H2, "Article 1"),
        (FP, "Except as expressly amended here, the Agreement remains in full force."),
        (H2, "Article 2 Delivery Deadline"),
        (FP, "The delivery deadline in Section 3.2 of the Agreement is changed to: Seller shall deliver all Goods in a single shipment no later than March 31, 2026."),
        (H2, "Article 3 Liquidated Damages"),
        (FP, "This amendment does not release Seller from liquidated damages for delivery after the new deadline. Damages remain governed by Section 8.2 of the Agreement and accrue from April 1, 2026."),
        (H2, "Article 4"),
        (FP, "This amendment takes effect when signed by both parties."),
        (BT, "Buyer: Harborview Components Inc."),
        (BT, "Seller: Meridian Sensors Pte. Ltd."),
    ]
    receipt = [
        (H1, "Delivery Receipt (fictional demo)"),
        (FP, "Related agreement: DEMO-2026-018"),
        (BT, "Goods: MX-200 industrial sensors"),
        (BT, "Quantity: 1,000 units"),
        (BT, "Packaging: intact"),
        (BT, "Delivered by: Meridian Sensors Pte. Ltd."),
        (BT, "Delivered to: Harborview Components Inc., 1 Harbor Way warehouse, Seattle"),
        (BT, "Received by: Warehouse supervisor Sam Rowan"),
        (BT, "Date received: April 18, 2026"),
        (BT, "Note: Quantity matches the delivery note; quality inspection pending."),
    ]
    corr = [
        (H1, "Correspondence Excerpt (fictional demo)"),
        (FP, "Source: emails and chat messages between the parties' account managers, lightly edited."),
        (H2, "2026-04-02 09:15 Chat"),
        (FP, "Buyer, Procurement - Dana Whitfield:"),
        (BT, "Wei Lin, the amendment set March 31 for delivery and that date has passed. When will the goods arrive? Our line is waiting."),
        (H2, "2026-04-02 10:40 Chat"),
        (FP, "Seller, Sales - Wei Lin Tan:"),
        (BT, "Sorry Dana, the chips are still in transit. I'm pushing to get them out, expected mid-month."),
        (H2, "2026-04-10 16:22 Email"),
        (FP, "From: Wei Lin Tan (Meridian Sensors Pte. Ltd.)"),
        (BT, "Subject: Delivery delay on DEMO-2026-018"),
        (BT, "Dana, due to a second delay at our chip supplier we could not deliver by March 31 as the amendment requires, and we apologize for the delay. We now expect delivery to your warehouse around April 18."),
        (BT, "On liability for the delay, we are willing to discuss it with you after delivery."),
        (H2, "2026-04-19 11:05 Chat"),
        (FP, "Buyer, Procurement - Dana Whitfield:"),
        (BT, "Received yesterday, quantity is fine, we will inspect quality this week. Please send a proposal on the liquidated damages."),
    ]
    docs = {"01-Supply-Agreement.docx": contract, "02-Amendment-No-1.docx": amendment,
            "03-Delivery-Receipt.docx": receipt, "04-Correspondence.docx": corr}
    for name, paras in docs.items():
        emit(out, name, body_doc(TEMPLATE_DOC, paras))
    base = body_doc(TEMPLATE_DOC, contract)
    emit(out, "01-Supply-Agreement-AI-redline.docx", rewrite(rewrite(rewrite(base, "3.2 Delivery deadline", [
        ("keep", "3.2 Delivery deadline: Seller shall deliver all Goods in a single shipment no later than March "), ("del", "15"), ("ins", "31"),
        ("keep", ", 2026.")]),
        "5.1 Buyer shall pay", [("keep", "5.1 Buyer shall pay the total price in one payment within 15 days after acceptance"),
                               ("ins", " and receipt of Seller's commercial invoice"), ("keep", ".")]),
        "8.2 If Seller delivers late", [("keep", "8.2 If Seller delivers late, "), ("ins", "starting April 1, 2026, "),
        ("keep", "Seller shall pay Buyer liquidated damages of 0.05% of the total price for each day of delay, capped at 10% of the total price.")]))
    emit(out, "01-Supply-Agreement-main-line.docx", plain(base, "3.2 Delivery deadline",
         "3.2 Delivery deadline: Seller shall deliver all Goods in a single shipment no later than March 31, 2026."))
    emit(out, "01-Supply-Agreement-alt-draft.docx", plain(plain(base, "3.2 Delivery deadline",
         "3.2 Delivery deadline: Seller shall deliver all Goods in a single shipment no later than April 10, 2026."),
         "8.2 If Seller delivers late", "8.2 If Seller delivers late, Seller shall pay Buyer liquidated damages of 0.08% of the total price for each day of delay, capped at 20% of the total price."))
    keys = ["EVID_DEMO_DELAY", "EVID_DEMO_ADMIT", "EVID_DEMO_PENALTY"]
    T = ["Seller delivered 18 days late", "Seller admitted the delay", "Late-delivery damages at 0.05% per day"]
    r = lambda t: run(t)
    paras = [
        (H1, "Breach Risk Analysis (AI-generated, fictional demo)"),
        (BT, "Agreement DEMO-2026-018 and Amendment No. 1. Each blue conclusion carries an evidence link: open Review > Sources in the editor toolbar and click a quote to jump to the source passage."),
        (H2, "1. Seller's breach"),
        (BT, r("1. Fact: ") + link_run(0, T[0]) + r(". Amendment No. 1 moved the deadline to March 31, 2026; the delivery receipt shows actual delivery on April 18, 2026.")),
        (BT, r("2. Fact: ") + link_run(1, T[1]) + r(". On April 10 the seller emailed that it could not meet the amended deadline and apologized.")),
        (H2, "2. Liquidated damages"),
        (BT, r("3. Basis: ") + link_run(2, T[2]) + r(", under Section 8.2 (not 8.1, which is the buyer's late payment at 0.03%). On USD 800,000 and 18 days: 800,000 x 0.05% x 18 = USD 7,200, below the 10% cap.")),
        (H2, "3. Evidence gap"),
        (BT, r("4. Whether Buyer paid in full: the materials contain no payment record (Section 5.1 only states the obligation). There is no payment proof, so this report links nothing; ask the client for it.")),
    ]
    emit(out, "AI-Breach-Risk-Report.docx", body_doc(base, paras), rels_for(keys))
    story = {
        "lang": "en",
        "project": "Demo matter: equipment supply dispute (AI WorkDeck 5-minute demo)",
        "files": {"contract": "01-Supply-Agreement.docx", "amendment": "02-Amendment-No-1.docx", "receipt": "03-Delivery-Receipt.docx",
                  "correspondence": "04-Correspondence.docx", "redline": "01-Supply-Agreement-AI-redline.docx",
                  "report": "AI-Breach-Risk-Report.docx", "contractMain": "01-Supply-Agreement-main-line.docx",
                  "contractDraft": "01-Supply-Agreement-alt-draft.docx"},
        "links": [
            {"linkKey": keys[0], "anchorText": T[0], "sectionPath": "1", "sectionTitle": "Seller's breach", "targets": [
                {"file": "receipt", "quote": "Date received: April 18, 2026", "note": "Actual delivery date"},
                {"file": "amendment", "quote": "no later than March 31, 2026", "note": "Amended deadline"}]},
            {"linkKey": keys[1], "anchorText": T[1], "sectionPath": "1", "sectionTitle": "Seller's breach", "targets": [
                {"file": "correspondence", "quote": "we apologize for the delay", "note": "2026-04-10 16:22 email"}]},
            {"linkKey": keys[2], "anchorText": T[2], "sectionPath": "2", "sectionTitle": "Liquidated damages", "targets": [
                {"file": "contract", "quote": "0.05% of the total price for each day of delay", "note": "Section 8.2 (not 8.1)"}]},
        ],
        "receiptQuote": "Date received: April 18, 2026",
        "draftName": "Alternative draft: new deadline and damages",
        "titles": {"base": "Initial materials: 4 case documents + AI redline + AI report",
                   "draft": "Alternative draft: deadline April 10, damages 0.08% per day",
                   "main": "Main line: deadline March 31 per Amendment No. 1"},
    }
    (out / "story.json").write_text(json.dumps(story, ensure_ascii=False, indent=2) + "\n", encoding="utf8")


for lang, fn in (("zh", build_zh), ("en", build_en)):
    out = ROOT / "demo/seed" / lang
    out.mkdir(parents=True, exist_ok=True)
    for old in out.glob("*.docx"):
        old.unlink()
    fn(out)
    print(lang, sorted(p.name for p in out.glob("*.docx")))
