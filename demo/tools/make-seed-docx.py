#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Regenerate demo/seed/*.docx from fixtures/evidence-demo-1076/01-*.docx (all fictional).

Output is deterministic (fixed zip timestamps). The generated files are committed;
run this only when the demo storyline changes:  python3 demo/tools/make-seed-docx.py
"""
import re, zipfile, pathlib, html

ROOT = pathlib.Path(__file__).resolve().parents[2]
SRC = ROOT / "fixtures/evidence-demo-1076/01-购销合同.docx"
OUT = ROOT / "demo/seed"
RPR = '<w:rPr><w:rFonts w:hint="eastAsia"/></w:rPr>'
AUTHOR = "AI WorkDeck"  # the name the real AI signs its redlines with (frontend AI_AUTHOR)
DATE = "2026-04-20T09:00:00Z"
_rev = [100]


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


def rewrite(doc, needle, segments):
    """Replace the single paragraph containing `needle` by `segments` [(kind, text)]."""
    hits = [m for m in re.finditer(r"<w:p>.*?</w:p>", doc, re.S) if needle in para_text(m.group(0))]
    assert len(hits) == 1, (needle, len(hits))
    m = hits[0]
    old = para_text(m.group(0))
    kept = "".join(t for k, t in segments if k != "ins")
    assert kept == old, f"segments must reproduce the old text:\n{kept}\n{old}"
    ppr = re.search(r"<w:pPr>.*?</w:pPr>", m.group(0), re.S)
    new = "<w:p>" + (ppr.group(0) if ppr else "") + "".join(run(t, k) for k, t in segments) + "</w:p>"
    return doc[:m.start()] + new + doc[m.end():]


def plain(doc, needle, new_text):
    """Replace one paragraph's text with new_text (untracked)."""
    hits = [m for m in re.finditer(r"<w:p>.*?</w:p>", doc, re.S) if needle in para_text(m.group(0))]
    assert len(hits) == 1, (needle, len(hits))
    m = hits[0]
    ppr = re.search(r"<w:pPr>.*?</w:pPr>", m.group(0), re.S)
    return doc[:m.start()] + "<w:p>" + (ppr.group(0) if ppr else "") + run(new_text) + "</w:p>" + doc[m.end():]


def variant(name, edit):
    parts = read_parts(SRC)
    out = []
    for n, data in parts:
        if n == "word/document.xml":
            data = edit(data.decode("utf8")).encode("utf8")
        out.append((n, data))
    write_parts(OUT / name, out)


# ---- 1. AI redline proposal: three pending tracked changes -----------------------------------
def redline(doc):
    doc = rewrite(doc, "3.2 交付期限", [
        ("keep", "3.2 交付期限：乙方应于 2026 年 3 月 "), ("del", "15"), ("ins", "31"),
        ("keep", " 日前一次性交付全部货物。")])
    doc = rewrite(doc, "5.1 甲方应于", [
        ("keep", "5.1 甲方应于验收合格后 15 日内"), ("ins", "且收到乙方开具的增值税专用发票后"),
        ("keep", "一次性支付合同总价。")])
    doc = rewrite(doc, "8.2 乙方逾期交货", [
        ("keep", "8.2 乙方逾期交货的，"), ("ins", "自 2026 年 4 月 1 日起，"),
        ("keep", "每逾期一日按合同总价的万分之五向甲方支付违约金，累计不超过合同总价的 10%。")])
    return doc


variant("01-购销合同-AI修订建议.docx", redline)


# ---- 2. Git merge story: two diverging versions of the contract -------------------------------
def mainline(doc):  # accepted on the main line: the delivery date follows the supplement
    return plain(doc, "3.2 交付期限", "3.2 交付期限：乙方应于 2026 年 3 月 31 日前一次性交付全部货物。")


def alt_draft(doc):  # the "alternative draft": a different date AND a heavier penalty
    doc = plain(doc, "3.2 交付期限", "3.2 交付期限：乙方应于 2026 年 4 月 10 日前一次性交付全部货物。")
    return plain(doc, "8.2 乙方逾期交货",
                 "8.2 乙方逾期交货的，每逾期一日按合同总价的万分之八向甲方支付违约金，累计不超过合同总价的 20%。")


variant("01-购销合同-主线版.docx", mainline)
variant("01-购销合同-备选稿.docx", alt_draft)


# ---- 3. AI risk report with evidence hyperlinks ----------------------------------------------
LINKS = [  # (linkKey, anchor text)
    ("EVID_DEMO_DELAY", "卖方逾期交货 18 天"),
    ("EVID_DEMO_ADMIT", "卖方自认延迟"),
    ("EVID_DEMO_PENALTY", "逾期交货违约金按日万分之五计"),
]


def report(doc):
    body = re.search(r"<w:body>(.*)</w:body>", doc, re.S)
    sect = re.search(r"<w:sectPr.*?</w:sectPr>", body.group(1), re.S)
    H1 = '<w:pPr><w:pStyle w:val="Heading1"/></w:pPr>'
    H2 = '<w:pPr><w:pStyle w:val="Heading2"/></w:pPr>'
    BT = '<w:pPr><w:pStyle w:val="BodyText"/></w:pPr>'

    def p(ppr, *runs):
        return f"<w:p>{ppr}{''.join(runs)}</w:p>"

    def link(i):
        key, text = LINKS[i]
        return (f'<w:hyperlink r:id="rIdDemoEv{i}" w:history="1"><w:r><w:rPr><w:rFonts w:hint="eastAsia"/>'
                f'<w:color w:val="0563C1"/><w:u w:val="single"/></w:rPr><w:t xml:space="preserve">{text}</w:t></w:r></w:hyperlink>')

    paras = [
        p(H1, run("违约风险分析报告（AI 生成，纯虚构演示）")),
        p(BT, run("合同：DEMO-2026-018《设备购销合同》及补充协议。每条结论的蓝色文字都挂着证据链接：打开工具栏「审阅」（Review）里的「来源」（Sources）页，点其中的引文，直接跳到原文。")),
        p(H2, run("一、乙方（卖方）违约事实")),
        p(BT, run("1. 事实："), link(0), run("。补充协议第二条将交付期限延至 2026 年 3 月 31 日前，签收单载明实际交付日为 2026 年 4 月 18 日。")),
        p(BT, run("2. 事实："), link(1), run("。乙方 2026-04-10 邮件承认未能按补充协议约定的期限交货，并表示歉意。")),
        p(H2, run("二、违约金")),
        p(BT, run("3. 依据："), link(2), run("，适用原合同第 8.2 条（不是第 8.1 条，8.1 是买方逾期付款，为万分之三）。"
                                        "按合同总价 800,000 元、逾期 18 天估算：800,000 × 0.05% × 18 = 7,200 元，未达 10% 上限。")),
        p(H2, run("三、证据缺口")),
        p(BT, run("4. 买方是否已付全款：材料中没有支付记录（合同 5.1 只约定了付款义务），缺付款凭证，本报告不建证据链接，建议向客户补充。")),
    ]
    return doc[:body.start(1)] + "".join(paras) + (sect.group(0) if sect else "") + doc[body.end(1):]


parts = []
for n, data in read_parts(SRC):
    if n == "word/document.xml":
        data = report(data.decode("utf8")).encode("utf8")
    elif n == "word/_rels/document.xml.rels":
        rels = "".join(
            f'<Relationship Id="rIdDemoEv{i}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink" '
            f'Target="checkba://filelink?k={k}" TargetMode="External"/>' for i, (k, _) in enumerate(LINKS))
        data = data.decode("utf8").replace("</Relationships>", rels + "</Relationships>").encode("utf8")
    parts.append((n, data))
write_parts(OUT / "AI-违约风险分析报告.docx", parts)
print("wrote", sorted(p.name for p in OUT.glob("*.docx")))
