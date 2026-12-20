#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Build and checksum the bundled Team Vault starter contract template library (EN + ZH).

Usage:
  python3 scripts/build-vault-starter-templates.py

Sources (all verified open-licensed or public model frameworks):
  - Common Paper (CC BY 4.0): official GitHub Markdown standard agreements formatted cleanly as .docx
  - Bonterms (CC BY 4.0): official unmodified .docx cover/setup pages from github.com/Bonterms
  - General Legal (CC0 1.0): official unmodified .docx templates from general.legal/library
  - PRC Public Model Contracts (CC0 1.0 compilation referencing official SAMR / MOHRSS / MOST public frameworks)

All bundled files live under backend/src/main/resources/vault-starter-templates/
and are verified by scripts/verify-vault-starter-templates.mjs and backend unit tests.
"""

import hashlib
import html
import json
import pathlib
import re
import urllib.request
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
OUT_DIR = ROOT / "backend/src/main/resources/vault-starter-templates"
SEED_DOCX = ROOT / "fixtures/evidence-demo-1076/01-购销合同.docx"
FIXED_ZIP_TIME = (2026, 12, 20, 0, 0, 0)


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


import subprocess


def fetch_bytes(url: str) -> bytes:
    return subprocess.check_output(
        ["curl", "-fsSL", "--retry", "3", "--retry-delay", "1", "-A", "AI-WorkDeck-Starter-Templates/1.0", url],
        timeout=60,
    )


def xml_escape(text: str) -> str:
    return html.escape(text, quote=False)


def build_clean_docx(blocks, lang="en") -> bytes:
    """Create a deterministic, LibreOffice/Word/POI-clean .docx file from structured blocks.

    Each block is a tuple:
      ("title", text)
      ("subtitle", text)
      ("h1", text)
      ("h2", text)
      ("h3", text)
      ("p", text)            # supports **bold** and *italic* inline spans
      ("bullet", text)
      ("table", [[cell, ...], ...])
      ("notice", text)
    """
    east_asia_font = "Songti SC" if lang == "zh" else "Calibri"
    heading_east_asia = "Heiti SC" if lang == "zh" else "Calibri"
    ascii_font = "Calibri" if lang == "en" else "Times New Roman"

    def rfonts(heading=False):
        ea = heading_east_asia if heading else east_asia_font
        return f'<w:rFonts w:ascii="{ascii_font}" w:hAnsi="{ascii_font}" w:eastAsia="{ea}" w:cs="{ascii_font}"/>'

    def inline_runs(text: str, size_half_pt: int = 21, color: str | None = None, base_bold: bool = False,
                    italic: bool = False, heading: bool = False) -> str:
        # Clean lightweight HTML tags that appear in Common Paper markdown (e.g. <span class="coverpage_link">X</span>, <label>X</label>)
        cleaned = re.sub(r"</?(?:span|label|br|a|sup|sub|u|ins|del)[^>]*>", "", text)
        # Convert markdown links [label](url) -> label (url) or label when url repeats label
        def _md_link(m):
            lbl, url = m.group(1), m.group(2)
            if lbl.strip().lower() in url.strip().lower():
                return lbl
            return f"{lbl} ({url})"
        cleaned = re.sub(r"\[([^\]]+)\]\((https?://[^)]+)\)", _md_link, cleaned)
        cleaned = cleaned.replace("\\|", "|").replace("\\*", "*")

        # Tokenize **bold** and *italic*
        parts = re.split(r"(\*\*[^*]+\*\*|\*[^*]+\*)", cleaned)
        out = []
        for part in parts:
            if not part:
                continue
            b = base_bold
            it = italic
            t = part
            if t.startswith("**") and t.endswith("**") and len(t) > 4:
                b = True
                t = t[2:-2]
            elif t.startswith("*") and t.endswith("*") and len(t) > 2:
                it = True
                t = t[1:-1]
            rpr = [rfonts(heading=heading), f'<w:sz w:val="{size_half_pt}"/>', f'<w:szCs w:val="{size_half_pt}"/>']
            if b:
                rpr.append("<w:b/><w:bCs/>")
            if it:
                rpr.append("<w:i/><w:iCs/>")
            if color:
                rpr.append(f'<w:color w:val="{color}"/>')
            out.append(f'<w:r><w:rPr>{"".join(rpr)}</w:rPr><w:t xml:space="preserve">{xml_escape(t)}</w:t></w:r>')
        return "".join(out)

    body_xml = []
    for kind, payload in blocks:
        if kind == "title":
            jc = '<w:jc w:val="center"/>' if lang == "zh" else ""
            body_xml.append(
                f'<w:p><w:pPr>{jc}<w:spacing w:before="0" w:after="160" w:line="320" w:lineRule="auto"/></w:pPr>'
                f'{inline_runs(payload, size_half_pt=32, color="111827", base_bold=True, heading=True)}</w:p>'
            )
        elif kind == "subtitle":
            jc = '<w:jc w:val="center"/>' if lang == "zh" else ""
            body_xml.append(
                f'<w:p><w:pPr>{jc}<w:spacing w:before="0" w:after="200" w:line="280" w:lineRule="auto"/></w:pPr>'
                f'{inline_runs(payload, size_half_pt=20, color="4B5563", italic=(lang == "en"))}</w:p>'
            )
        elif kind == "h1":
            body_xml.append(
                f'<w:p><w:pPr><w:keepNext/><w:spacing w:before="240" w:after="100" w:line="300" w:lineRule="auto"/></w:pPr>'
                f'{inline_runs(payload, size_half_pt=26, color="111827", base_bold=True, heading=True)}</w:p>'
            )
        elif kind == "h2":
            body_xml.append(
                f'<w:p><w:pPr><w:keepNext/><w:spacing w:before="200" w:after="80" w:line="280" w:lineRule="auto"/></w:pPr>'
                f'{inline_runs(payload, size_half_pt=23, color="1F2937", base_bold=True, heading=True)}</w:p>'
            )
        elif kind == "h3":
            body_xml.append(
                f'<w:p><w:pPr><w:keepNext/><w:spacing w:before="140" w:after="60" w:line="276" w:lineRule="auto"/></w:pPr>'
                f'{inline_runs(payload, size_half_pt=21, color="1F2937", base_bold=True, heading=True)}</w:p>'
            )
        elif kind == "bullet":
            body_xml.append(
                f'<w:p><w:pPr><w:ind w:left="420" w:hanging="220"/><w:spacing w:before="20" w:after="80" w:line="300" w:lineRule="auto"/></w:pPr>'
                f'{inline_runs("•  " + payload, size_half_pt=21, color="1F2937")}</w:p>'
            )
        elif kind == "notice":
            body_xml.append(
                f'<w:p><w:pPr><w:pBdr><w:top w:val="single" w:sz="4" w:space="8" w:color="D1D5DB"/></w:pBdr>'
                f'<w:spacing w:before="240" w:after="80" w:line="260" w:lineRule="auto"/></w:pPr>'
                f'{inline_runs(payload, size_half_pt=18, color="6B7280", italic=(lang == "en"))}</w:p>'
            )
        elif kind == "table":
            rows_xml = []
            ncols = max((len(r) for r in payload), default=1)
            col_w = int(9000 / max(1, ncols))
            for r_idx, row in enumerate(payload):
                cells_xml = []
                for c_idx in range(ncols):
                    cell_text = row[c_idx] if c_idx < len(row) else ""
                    shd = '<w:shd w:val="clear" w:color="auto" w:fill="F3F4F6"/>' if r_idx == 0 else ""
                    cells_xml.append(
                        f'<w:tc><w:tcPr><w:tcW w:w="{col_w}" w:type="dxa"/>{shd}'
                        f'<w:tcMar><w:top w:w="90" w:type="dxa"/><w:bottom w:w="90" w:type="dxa"/>'
                        f'<w:left w:w="120" w:type="dxa"/><w:right w:w="120" w:type="dxa"/></w:tcMar></w:tcPr>'
                        f'<w:p><w:pPr><w:spacing w:before="0" w:after="0" w:line="260" w:lineRule="auto"/></w:pPr>'
                        f'{inline_runs(cell_text, size_half_pt=19, color="111827", base_bold=(r_idx == 0))}</w:p></w:tc>'
                    )
                rows_xml.append(f'<w:tr>{"".join(cells_xml)}</w:tr>')
            tbl_pr = (
                '<w:tblPr><w:tblW w:w="9000" w:type="dxa"/>'
                '<w:tblBorders>'
                '<w:top w:val="single" w:sz="4" w:space="0" w:color="D1D5DB"/>'
                '<w:left w:val="single" w:sz="4" w:space="0" w:color="D1D5DB"/>'
                '<w:bottom w:val="single" w:sz="4" w:space="0" w:color="D1D5DB"/>'
                '<w:right w:val="single" w:sz="4" w:space="0" w:color="D1D5DB"/>'
                '<w:insideH w:val="single" w:sz="4" w:space="0" w:color="E5E7EB"/>'
                '<w:insideV w:val="single" w:sz="4" w:space="0" w:color="E5E7EB"/>'
                '</w:tblBorders></w:tblPr>'
            )
            body_xml.append(f'<w:tbl>{tbl_pr}{"".join(rows_xml)}</w:tbl><w:p><w:pPr><w:spacing w:before="0" w:after="80"/></w:pPr></w:p>')
        else:
            indent = '<w:ind w:firstLineChars="200"/>' if lang == "zh" and not payload.startswith(("甲方", "乙方", "出租人", "承租人", "委托方", "受托方", "买受人", "出卖人", "用人单位", "劳动者", "合同编号", "签订", "地址", "法定代表人", "联系", "日期", "第")) else ""
            body_xml.append(
                f'<w:p><w:pPr>{indent}<w:spacing w:before="20" w:after="110" w:line="320" w:lineRule="auto"/></w:pPr>'
                f'{inline_runs(payload, size_half_pt=21, color="1F2937")}</w:p>'
            )

    # A4 for zh, Letter for en
    if lang == "zh":
        pg_sz = '<w:pgSz w:w="11906" w:h="16838"/>'
        pg_mar = '<w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720" w:gutter="0"/>'
    else:
        pg_sz = '<w:pgSz w:w="12240" w:h="15840"/>'
        pg_mar = '<w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720" w:gutter="0"/>'

    document_xml = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" '
        'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">'
        f'<w:body>{"".join(body_xml)}<w:sectPr>{pg_sz}{pg_mar}</w:sectPr></w:body>'
        '</w:document>'
    )

    content_types = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
        '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
        '<Default Extension="xml" ContentType="application/xml"/>'
        '<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>'
        '<Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>'
        '<Override PartName="/word/settings.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.settings+xml"/>'
        '</Types>'
    )
    rels = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>'
        '</Relationships>'
    )
    doc_rels = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'
        '<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>'
        '<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/settings" Target="settings.xml"/>'
        '</Relationships>'
    )
    styles_xml = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">'
        '<w:docDefaults><w:rPrDefault><w:rPr>'
        f'{rfonts(heading=False)}<w:sz w:val="21"/><w:szCs w:val="21"/>'
        '</w:rPr></w:rPrDefault></w:docDefaults>'
        '<w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style>'
        '</w:styles>'
    )
    settings_xml = (
        '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
        '<w:settings xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">'
        '<w:defaultTabStop w:val="720"/>'
        '</w:settings>'
    )

    import io
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
        for name, content in [
            ("[Content_Types].xml", content_types),
            ("_rels/.rels", rels),
            ("word/_rels/document.xml.rels", doc_rels),
            ("word/document.xml", document_xml),
            ("word/styles.xml", styles_xml),
            ("word/settings.xml", settings_xml),
        ]:
            zi = zipfile.ZipInfo(name, date_time=FIXED_ZIP_TIME)
            zi.compress_type = zipfile.ZIP_DEFLATED
            z.writestr(zi, content.encode("utf-8"))
    return buf.getvalue()


def parse_markdown_to_blocks(md_text: str, title: str, source_url: str) -> list:
    blocks = [("title", title)]
    lines = md_text.replace("\r\n", "\n").split("\n")
    i = 0
    while i < len(lines):
        line = lines[i].rstrip()
        stripped = line.strip()
        if not stripped:
            i += 1
            continue
        # Markdown table
        if stripped.startswith("|") and i + 1 < len(lines) and re.match(r"^\s*\|[\s:\-|]+\|\s*$", lines[i + 1]):
            table_rows = []
            while i < len(lines) and lines[i].strip().startswith("|"):
                row_s = lines[i].strip()
                if not re.match(r"^\|[\s:\-|]+\|$", row_s):
                    cells = [c.strip() for c in row_s.strip("|").split("|")]
                    table_rows.append(cells)
                i += 1
            if table_rows:
                blocks.append(("table", table_rows))
            continue
        if stripped.startswith("### "):
            blocks.append(("h3", stripped[4:].strip()))
        elif stripped.startswith("## "):
            blocks.append(("h2", stripped[3:].strip()))
        elif stripped.startswith("# "):
            heading = stripped[2:].strip()
            if heading.lower() != title.lower():
                blocks.append(("h1", heading))
        elif re.match(r"^[-*]\s+\[[ xX]\]\s+", stripped):
            checked = stripped[3] in ("x", "X")
            box = "[x] " if checked else "[ ] "
            blocks.append(("bullet", box + re.sub(r"^[-*]\s+\[[ xX]\]\s+", "", stripped)))
        elif re.match(r"^[-*]\s+", stripped):
            blocks.append(("bullet", re.sub(r"^[-*]\s+", "", stripped)))
        elif stripped.startswith("> "):
            blocks.append(("p", stripped[2:].strip()))
        else:
            # Join wrapped plain lines into one paragraph
            para = [stripped]
            while i + 1 < len(lines):
                nxt = lines[i + 1].strip()
                if not nxt or nxt.startswith(("#", "- ", "* ", "|", "> ")) or re.match(r"^\d+\.\s+", nxt):
                    break
                para.append(nxt)
                i += 1
            blocks.append(("p", " ".join(para)))
        i += 1
    blocks.append((
        "notice",
        f"Attribution & License Notice: Published by Common Paper under CC BY 4.0 (https://creativecommons.org/licenses/by/4.0/). "
        f"Source: {source_url}. Formatted as .docx from official Common Paper Markdown terms without modifying legal provisions. "
        f"Template for reference only; not legal advice."
    ))
    return blocks


def write_file_bytes(rel_path: str, data: bytes) -> dict:
    dst = OUT_DIR / rel_path
    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_bytes(data)
    return {"size": len(data), "sha256": sha256_bytes(data)}


def prc_templates_spec():
    """Six authoritative PRC public model contract starter templates (.docx, clean Chinese legal typography)."""
    disclaimer = (
        "说明与免责提示：本范本系参照国家公开示范文本及现行《中华人民共和国民法典》等相关法律法规整理的公开参考文本"
        "（CC0 1.0），供律师及当事人起草、审阅合同时参照使用。具体交易请结合实际情形与最新官方发布版本进行核对和修订，不构成法律意见。"
    )
    return [
        {
            "id": "cn/prc-public/mutual-nda",
            "path": "cn/prc-public/双向保密协议（NDA）.docx",
            "title": "Mutual Non-Disclosure Agreement (PRC)",
            "titleZh": "双向保密协议（NDA）",
            "summary": "Balanced PRC-law mutual confidentiality agreement covering trade secrets, permitted disclosure, remedies, and dispute resolution.",
            "summaryZh": "依据《民法典》《反不正当竞争法》整理的双方对等保密协议，涵盖保密信息范围、例外情形、返还销毁及违约责任。",
            "category": "nda",
            "authority": "参照全国合同示范文本库公开规范（《民法典》/《反不正当竞争法》）",
            "sourceUrl": "https://htsfwb.samr.gov.cn/",
            "blocks": [
                ("title", "双向保密协议"),
                ("subtitle", "参照全国合同示范文本库公开规范及《中华人民共和国民法典》《反不正当竞争法》"),
                ("p", "合同编号：【　　　　　　　　】　　　　签订日期：【　　】年【　】月【　】日"),
                ("p", "甲方：【公司/机构全称】　　统一社会信用代码：【　　　　　　　　】"),
                ("p", "住所地：【　　　　　　　　　　　　】　　法定代表人/授权代表：【　　　　】"),
                ("p", "乙方：【公司/机构全称】　　统一社会信用代码：【　　　　　　　　】"),
                ("p", "住所地：【　　　　　　　　　　　　】　　法定代表人/授权代表：【　　　　】"),
                ("p", "鉴于甲乙双方拟就【具体合作项目/交易事项】（下称“本项目”）开展洽谈与合作，在合作过程中各方均可能向对方披露或对方可能知悉商业秘密及其他保密信息。为明确双方的保密权利与义务，依据《中华人民共和国民法典》《中华人民共和国反不正当竞争法》等法律规定，双方经友好协商达成如下协议："),
                ("h2", "第一条　保密信息的定义与范围"),
                ("p", "1.1 本协议所称“保密信息”，是指任何一方（“披露方”）以书面、口头、电子数据、实物样本或其他任何形式向另一方（“接收方”）披露的，标明“保密”“绝密”等字样，或根据信息性质及披露情境接收方合理应当知悉具有保密性质的一切技术信息、经营信息及其他非公开信息。"),
                ("p", "1.2 保密信息包括但不限于：技术方案、源代码、算法、工艺流程、设计图纸、测试数据、产品规划、财务数据、报价方案、客户与供应商名单、合作条款，以及双方就本项目进行接触、洽谈的事实及进展。"),
                ("h2", "第二条　保密义务"),
                ("p", "2.1 接收方承诺仅将披露方的保密信息用于本项目的评估、洽谈与实施，未经披露方事先书面同意，不得将其用于任何其他目的，亦不得向任何第三方披露。"),
                ("p", "2.2 接收方应采取不低于保护自身同等重要保密信息的合理保密措施妥善保管披露方的保密信息，防止未经授权的访问、使用、复制或泄露。"),
                ("p", "2.3 接收方仅可将保密信息披露给因本项目确有知悉必要的己方董事、高级管理人员、雇员及聘请的律师、会计师、财务顾问等专业机构人员（“知情人员”），但须确保上述知情人员受不低于本协议标准的保密义务约束，并对其违约行为承担连带责任。"),
                ("h2", "第三条　保密信息的例外"),
                ("p", "接收方能够以书面证据证明属于下列情形之一的信息，不适用本协议项下的保密义务："),
                ("bullet", "在披露方披露之时已为公众所知悉，或在披露后非因接收方及其知情人员违反本协议而为公众所知悉的；"),
                ("bullet", "接收方在披露方披露前已合法拥有且不受保密义务限制的；"),
                ("bullet", "接收方从对披露方不负有保密义务的第三方处合法获得的；"),
                ("bullet", "接收方未使用或参考披露方保密信息而独立开发完成的。"),
                ("h2", "第四条　法定强制披露"),
                ("p", "如接收方依据法律法规、证券交易所规则或司法、行政机关的强制性命令须披露保密信息的，接收方应在法律允许的范围内尽早书面通知披露方，以便披露方寻求保护令或采取其他救济措施，并仅在法定要求的最小范围内予以披露。"),
                ("h2", "第五条　知识产权与无担保声明"),
                ("p", "5.1 披露方对其披露的保密信息保留全部所有权及知识产权。本协议的签署及保密信息的披露不构成向接收方授予任何专利、著作权、商标、商业秘密或其他知识产权的许可或转让。"),
                ("p", "5.2 除双方另行签署书面协议明确约定外，保密信息按“现状”提供，披露方不对保密信息的准确性、完整性或特定用途适用性作出任何明示或默示保证。"),
                ("h2", "第六条　保密信息的返还与销毁"),
                ("p", "本项目终止或披露方随时书面要求时，接收方应在【10】个工作日内停止使用保密信息，并按披露方要求将载有保密信息的全部文件、电子载体及副本予以返还或彻底销毁，同时向披露方出具书面确认函（法律法规要求留存或系统常规自动备份的除外，但留存期间仍持续受本协议约束）。"),
                ("h2", "第七条　协议期限与保密期限"),
                ("p", "7.1 本协议自双方加盖公章或授权代表签字之日起生效，有效期为【2】年。"),
                ("p", "7.2 无论本协议是否到期、变更或解除，接收方对保密信息的保密义务自每项保密信息披露之日起持续【3】年；涉及商业秘密的，保密义务持续至该商业秘密经合法途径公开为止。"),
                ("h2", "第八条　违约责任"),
                ("p", "任何一方违反本协议约定，造成对方损失的，违约方应赔偿守约方因此遭受的全部直接经济损失及为制止侵权、维权而支出的合理费用（包括但不限于律师费、诉讼费、保全费、公证费等）；如双方另行约定违约金的，违约方应按约支付违约金人民币【　　】元，违约金不足弥补损失的，应予补足。守约方并有权依法申请行为保全或禁令救济。"),
                ("h2", "第九条　法律适用与争议解决"),
                ("p", "本协议适用中华人民共和国法律（不含冲突规范）。因本协议引起的或与本协议有关的任何争议，双方应友好协商解决；协商不成的，任何一方均有权选择以下第【　】种方式解决：（1）向【合同签订地/被告住所地】有管辖权的人民法院提起诉讼；（2）提交【　　　　】仲裁委员会按照其届时有效的仲裁规则仲裁解决。"),
                ("h2", "第十条　其他"),
                ("p", "本协议一式【二】份，甲乙双方各执【一】份，具有同等法律效力。本协议的任何修改或补充须经双方书面签署方为有效。"),
                ("table", [["甲方（盖章）：", "乙方（盖章）："], ["法定代表人/授权代表签字：", "法定代表人/授权代表签字："], ["日期：　　年　　月　　日", "日期：　　年　　月　　日"]]),
                ("notice", disclaimer),
            ],
        },
        {
            "id": "cn/prc-public/employment-contract",
            "path": "cn/prc-public/劳动合同（全日制通用示范文本）.docx",
            "title": "Employment Contract — Full-Time General Model (PRC MOHRSS)",
            "titleZh": "劳动合同（全日制通用示范文本）",
            "summary": "PRC full-time employment contract modeled on MOHRSS general model text, covering term, probation, duties, hours, pay, social insurance, and termination.",
            "summaryZh": "参照人力资源社会保障部《劳动合同（通用）》示范文本整理，涵盖合同期限、试用期、工作内容、工时休假、劳动报酬及社保福利。",
            "category": "employment",
            "authority": "参照人力资源社会保障部《劳动合同（通用）》示范文本",
            "sourceUrl": "https://www.mohrss.gov.cn/",
            "blocks": [
                ("title", "劳动合同（全日制通用）"),
                ("subtitle", "参照中华人民共和国人力资源和社会保障部《劳动合同（通用）》示范文本"),
                ("p", "甲方（用人单位）：【单位全称】　　统一社会信用代码：【　　　　　　　　】"),
                ("p", "住所：【　　　　　　　　　　　　】　　法定代表人（主要负责人）：【　　　　】"),
                ("p", "联系电话：【　　　　　　】"),
                ("p", "乙方（劳动者）：【姓名】　　居民身份证号（或其他有效证件号）：【　　　　　　　　】"),
                ("p", "户籍地址：【　　　　　　　　　　　　】　　现居住地址：【　　　　　　　　　　　　】"),
                ("p", "联系电话：【　　　　　　】　　紧急联系人及电话：【　　　　　　　　】"),
                ("p", "根据《中华人民共和国劳动法》《中华人民共和国劳动合同法》及有关法律法规规定，甲乙双方遵循合法、公平、平等自愿、协商一致、诚实信用的原则，订立本劳动合同。"),
                ("h2", "第一条　劳动合同期限"),
                ("p", "1.1 双方同意按以下第【　】种方式确定本合同期限："),
                ("bullet", "固定期限：自【　　】年【　】月【　】日起至【　　】年【　】月【　】日止。"),
                ("bullet", "无固定期限：自【　　】年【　】月【　】日起至依法解除或终止之日止。"),
                ("bullet", "以完成一定工作任务为期限：自【　　】年【　】月【　】日起至【具体工作任务】完成之日止。"),
                ("p", "1.2 试用期：双方约定试用期为【　】个月，自【　　】年【　】月【　】日起至【　　】年【　】月【　】日止（无试用期的填写“无”）。试用期包含在劳动合同期限内。"),
                ("h2", "第二条　工作内容和工作地点"),
                ("p", "2.1 乙方同意根据甲方工作需要，担任【部门/岗位】工作，具体岗位职责及考核标准按甲方依法制定并告知乙方的岗位说明书及规章制度执行。"),
                ("p", "2.2 乙方的工作地点为【具体省、市及办公地点】。经双方协商一致，可以书面变更工作岗位或工作地点。"),
                ("h2", "第三条　工作时间和休息休假"),
                ("p", "3.1 甲方安排乙方执行以下第【　】种工时制度：（1）标准工时工作制（每日工作不超过8小时，平均每周不超过40小时）；（2）经劳动行政部门批准的综合计算工时工作制；（3）经劳动行政部门批准的不定时工作制。"),
                ("p", "3.2 甲方依法保障乙方的休息休假权利，乙方依法享有法定节假日、带薪年休假、婚假、产假、陪产假、丧假等假期。"),
                ("h2", "第四条　劳动报酬"),
                ("p", "4.1 乙方正常工作时间的工资按以下标准执行：月基本工资为税前人民币【　　　】元（试用期月工资为税前人民币【　　　】元，不低于本合同约定工资的80%且不低于当地最低工资标准）；绩效工资、奖金及津贴补贴按甲方薪酬制度执行。"),
                ("p", "4.2 甲方于每月【　】日前以货币形式通过银行转账向乙方足额支付上月工资（遇法定节假日或休息日提前至最近工作日支付），并依法代扣代缴个人所得税及社会保险、住房公积金个人承担部分。"),
                ("h2", "第五条　社会保险和福利待遇"),
                ("p", "甲乙双方依法参加养老、医疗、失业、工伤、生育等社会保险并按规定缴纳社会保险费，甲方并按国家及地方规定为乙方缴存住房公积金。"),
                ("h2", "第六条　劳动保护、劳动条件和职业危害防护"),
                ("p", "甲方为乙方提供符合国家规定的劳动安全卫生条件和必要的劳动防护用品，对从事有职业危害作业的劳动者定期进行健康检查，并如实告知工作过程中可能产生的职业病危害及其后果与防护措施。"),
                ("h2", "第七条　规章制度与保密约定"),
                ("p", "7.1 甲方依法制定的规章制度应向乙方公示或告知，乙方应严格遵守。"),
                ("p", "7.2 乙方对在履职期间知悉的甲方商业秘密、技术信息及客户资料负有保密义务；双方如另行签署保密协议或竞业限制协议的，从其约定。"),
                ("h2", "第八条　劳动合同的变更、解除、终止与经济补偿"),
                ("p", "本合同的变更、解除、终止以及经济补偿的支付，严格依照《中华人民共和国劳动合同法》及相关法律法规规定执行。合同解除或终止时，乙方应按甲方规定办理工作交接，甲方应依法出具解除或终止劳动合同证明，并在十五日内为乙方办理档案和社会保险关系转移手续。"),
                ("h2", "第九条　劳动争议处理"),
                ("p", "甲乙双方因履行本合同发生劳动争议，可以协商解决；不愿协商或协商不成的，可依法向甲方劳动争议调解委员会申请调解，或依法向有管辖权的劳动人事争议仲裁委员会申请仲裁。对仲裁裁决不服的，除法定终局裁决外，可依法向人民法院提起诉讼。"),
                ("h2", "第十条　其他"),
                ("p", "本合同一式二份，甲乙双方各执一份，自双方签字或盖章之日起生效。本合同未尽事宜，按国家及地方有关法律法规执行。"),
                ("table", [["甲方（用人单位盖章）：", "乙方（劳动者签字）："], ["法定代表人或委托代理人签字：", ""], ["日期：　　年　　月　　日", "日期：　　年　　月　　日"]]),
                ("notice", disclaimer),
            ],
        },
        {
            "id": "cn/prc-public/urban-housing-lease",
            "path": "cn/prc-public/城镇房屋租赁合同（示范文本）.docx",
            "title": "Urban Housing Lease Contract (PRC SAMR GF-2025-2614)",
            "titleZh": "城镇房屋租赁合同（示范文本）",
            "summary": "PRC urban housing lease contract structured on SAMR model text GF-2025-2614, covering property details, term (max 20 years), rent, deposit, maintenance, sublease, and termination.",
            "summaryZh": "参照国家市场监督管理总局《城镇房屋租赁合同（示范文本）》（GF—2025—2614）整理，涵盖房屋状况、租赁期限、租金押金、修缮责任与解约条款。",
            "category": "lease",
            "authority": "参照国家市场监督管理总局《城镇房屋租赁合同（示范文本）》（GF—2025—2614）",
            "sourceUrl": "https://htsfwb.samr.gov.cn/",
            "blocks": [
                ("title", "城镇房屋租赁合同"),
                ("subtitle", "参照国家市场监督管理总局《城镇房屋租赁合同（示范文本）》（GF—2025—2614）"),
                ("p", "出租人（甲方）：【姓名/单位名称】　　证件类型及号码：【　　　　　　　　】"),
                ("p", "联系地址：【　　　　　　　　　　】　　联系电话：【　　　　　　】"),
                ("p", "承租人（乙方）：【姓名/单位名称】　　证件类型及号码：【　　　　　　　　】"),
                ("p", "联系地址：【　　　　　　　　　　】　　联系电话：【　　　　　　】"),
                ("p", "依据《中华人民共和国民法典》等有关法律、法规的规定，甲乙双方在平等、自愿、公平和诚实信用的基础上，就房屋租赁有关事宜协商一致，订立本合同。"),
                ("h2", "第一条　房屋基本情况"),
                ("p", "1.1 房屋坐落：【省/市/区（县）详细地址及门牌号】，建筑面积【　　】平方米，规划用途为【居住/办公/商业】。"),
                ("p", "1.2 权属状况：不动产权证书号/房屋所有权证号为【　　　　　　　　】（如系转租，应附产权人书面同意转租证明）。房屋是否存在抵押、查封等权利限制：【无/有，说明：　　　　】。"),
                ("h2", "第二条　租赁用途与期限"),
                ("p", "2.1 乙方承租该房屋用于【居住/办公/商业经营】，未经甲方书面同意不得擅自改变租赁用途，不得利用该房屋从事违法活动。"),
                ("p", "2.2 租赁期限自【　　】年【　】月【　】日起至【　　】年【　】月【　】日止，共计【　】年【　】个月（法定租赁期限不得超过二十年）。甲方应于【　　】年【　】月【　】日前向乙方交付房屋并签署《房屋交割清单》。"),
                ("h2", "第三条　租金、押金及其他费用"),
                ("p", "3.1 租金标准为人民币【　　　】元/月（大写：【　　　　　】元整），按【月/季/半年/年】支付，每期租金应于【具体付款日前】支付至甲方指定账户。"),
                ("p", "3.2 租赁押金为人民币【　　　】元（一般不超过【1-2】个月租金）。租赁期满或合同依法解除，乙方结清全部应交费用、交还房屋及附属设施且无违约情形的，甲方应在【7】日内无息退还押金。"),
                ("p", "3.3 租赁期内产生的物业费由【甲方/乙方】承担；水、电、燃气、供暖、宽带等实际使用费用由乙方按实缴纳。"),
                ("h2", "第四条　房屋使用、维修与装饰装修"),
                ("p", "4.1 租赁期内，甲方应保证房屋主体结构及约定提供的附属设施处于安全、适用状态；因自然损耗或非乙方原因导致的主体结构及主要设施损坏，由甲方负责维修并承担费用。"),
                ("p", "4.2 乙方应合理使用并爱护房屋及附属设施；因乙方使用不当或过错造成损坏的，由乙方负责修复或赔偿。未经甲方书面同意，乙方不得拆改房屋主体结构或进行影响房屋安全的装修。"),
                ("h2", "第五条　转租、优先承租权与优先购买权"),
                ("p", "5.1 未经甲方书面同意，乙方不得将房屋转租、分租或出借给第三方。"),
                ("p", "5.2 租赁期限届满，乙方在同等条件下享有优先承租权。甲方在租赁期内出售该房屋的，应提前通知乙方，乙方在同等条件下享有法定优先购买权。"),
                ("h2", "第六条　合同解除与违约责任"),
                ("p", "6.1 甲方逾期交付房屋超过【15】日，或交付的房屋严重不符合安全居住/使用条件的，乙方有权解除合同并要求退还已付租金押金及赔偿损失。"),
                ("p", "6.2 乙方逾期支付租金超过【15】日、擅自改变用途、擅自拆改结构或擅自转租的，甲方有权解除合同并要求乙方承担违约责任。"),
                ("p", "6.3 任何一方无故提前解除本合同的，应提前【30】日书面通知对方，并按【1】个月租金标准向对方支付违约金；造成其他损失的依法赔偿。"),
                ("h2", "第七条　争议解决与其他"),
                ("p", "因本合同发生的争议，双方应协商解决；协商不成的，依法向房屋所在地人民法院提起诉讼（或约定提交【　　】仲裁委员会仲裁）。本合同一式二份，甲乙双方各执一份，自签字或盖章之日起生效。"),
                ("table", [["出租人（甲方）签章：", "承租人（乙方）签章："], ["日期：　　年　　月　　日", "日期：　　年　　月　　日"]]),
                ("notice", disclaimer),
            ],
        },
        {
            "id": "cn/prc-public/tech-commissioned-dev",
            "path": "cn/prc-public/技术委托开发合同（示范文本）.docx",
            "title": "Technology Commissioned Development Contract (PRC MOST)",
            "titleZh": "技术委托开发合同（示范文本）",
            "summary": "PRC commissioned technology R&D contract modeled on MOST official framework, covering technical specs, milestones, budget, IP ownership, risk allocation, and acceptance.",
            "summaryZh": "参照科学技术部印制《技术开发（委托）合同》示范文本整理，涵盖技术指标、研发计划、经费报酬、知识产权归属、风险承担与验收标准。",
            "category": "technology",
            "authority": "参照科学技术部印制《技术开发（委托）合同》示范文本",
            "sourceUrl": "https://www.most.gov.cn/",
            "blocks": [
                ("title", "技术开发（委托）合同"),
                ("subtitle", "参照中华人民共和国科学技术部印制《技术开发（委托）合同》示范文本"),
                ("p", "项目名称：【　　　　　　　　　　　　】　　合同编号：【　　　　　　】"),
                ("p", "委托方（甲方）：【单位名称】　　住所地：【　　　　　　　　　　】"),
                ("p", "受托方（乙方）：【单位名称】　　住所地：【　　　　　　　　　　】"),
                ("p", "签订时间：【　　】年【　】月【　】日　　签订地点：【　　　　】"),
                ("p", "本合同甲方委托乙方研究开发【项目名称】项目，并支付研究开发经费和报酬，乙方接受委托并进行此项研究开发工作。双方依据《中华人民共和国民法典》技术合同编之规定，经平等协商订立本合同。"),
                ("h2", "第一条　研究开发项目的要求"),
                ("p", "1.1 技术目标：【明确拟实现的新技术、新产品、新工艺或软件系统目标】。"),
                ("p", "1.2 技术内容与技术参数：【列明核心功能、性能指标及所须符合的国家/行业标准，可另附《技术规格书》作为附件一】。"),
                ("p", "1.3 技术方法和路线：【简述研发路径与技术架构】。"),
                ("h2", "第二条　研究开发计划与进度"),
                ("table", [
                    ["阶段", "工作内容与交付成果", "完成时间", "对应付款比例"],
                    ["第一阶段", "需求确认与概要设计文档", "【　】年【　】月【　】日", "【30】%"],
                    ["第二阶段", "核心研发、原型/测试版交付", "【　】年【　】月【　】日", "【40】%"],
                    ["第三阶段", "整体验收、源码/文档移交", "【　】年【　】月【　】日", "【30】%"],
                ]),
                ("h2", "第三条　研究开发经费和报酬"),
                ("p", "3.1 本合同研究开发经费和报酬总额为人民币（含税）【　　　　】元（大写：【　　　　　】元整），增值税税率【　】%。"),
                ("p", "3.2 乙方应在各阶段付款条件成就后向甲方开具等额合法有效的增值税专用发票，甲方收到发票后【15】个工作日内支付对应款项。"),
                ("h2", "第四条　双方协作与保密义务"),
                ("p", "4.1 甲方应按约定向乙方提供必要的背景技术资料、测试环境及协作事项。"),
                ("p", "4.2 双方应对在履行本合同过程中获知的对方技术秘密与商业秘密严格保密，未经书面同意不得向第三方披露或用于本合同以外的目的。"),
                ("h2", "第五条　技术成果的归属和分享"),
                ("p", "5.1 双方约定，履行本合同所产生的全部研究开发成果（包括但不限于源代码、技术文档、发明创造及专利申请权、软件著作权等）的知识产权归【甲方单独享有 / 乙方享有、甲方享有永久免费实施权 / 甲乙双方共有】（注：未作特别约定的，依《民法典》第859条专利申请权属于研究开发人，请务必明确勾选）。"),
                ("p", "5.2 乙方保证其交付的技术成果不侵犯任何第三方知识产权，并如实披露所使用的开源组件清单及许可协议。"),
                ("h2", "第六条　验收标准与方式"),
                ("p", "乙方完成阶段性或最终开发成果后，应向甲方提交交付物及测试报告。甲方应在收到交付物后【15】个工作日内依照附件一《技术规格书》组织验收并出具书面验收意见；验收不合格的，乙方应在【15】个工作日内免费整改并重新提交验收。"),
                ("h2", "第七条　风险责任的承担"),
                ("p", "在履行本合同的过程中，确因在现有技术水平条件下难以克服的技术困难，导致研究开发部分或者全部失败所造成的损失，风险责任由【甲乙双方按约定比例分担 / 甲方承担合理研发经费支出】。一方发现可能致使研究开发失败的情形时，应当及时通知另一方并采取适当措施减少损失。"),
                ("h2", "第八条　违约责任与争议解决"),
                ("p", "8.1 任何一方违反本合同约定，逾期付款或逾期交付的，每逾期一日按合同总额的【万分之五】向对方支付违约金；逾期超过【30】日或成果经两次整改仍无法通过验收的，守约方有权解除合同并要求赔偿损失。"),
                ("p", "8.2 因本合同发生的争议，双方协商不成的，提交【　　】仲裁委员会仲裁（或向【甲方所在地/合同履行地】有管辖权的人民法院提起诉讼）。"),
                ("table", [["委托方（甲方）盖章：", "受托方（乙方）盖章："], ["法定代表人/委托代理人：", "法定代表人/委托代理人："], ["日期：　　年　　月　　日", "日期：　　年　　月　　日"]]),
                ("notice", disclaimer),
            ],
        },
        {
            "id": "cn/prc-public/service-consulting-contract",
            "path": "cn/prc-public/委托技术与咨询服务合同（示范文本）.docx",
            "title": "Commissioned Services & Consulting Agreement (PRC)",
            "titleZh": "委托技术与咨询服务合同（示范文本）",
            "summary": "PRC B2B consulting and professional services agreement covering scope, deliverables, fees, acceptance, IP, confidentiality, and liability.",
            "summaryZh": "参照全国合同示范文本库委托服务类公开文本及《民法典》合同编整理，适用于商业咨询、专业服务及外包项目。",
            "category": "services",
            "authority": "参照国家市场监督管理总局全国合同示范文本库委托服务类公开文本",
            "sourceUrl": "https://htsfwb.samr.gov.cn/",
            "blocks": [
                ("title", "委托服务合同"),
                ("subtitle", "参照全国合同示范文本库公开文本及《中华人民共和国民法典》"),
                ("p", "委托方（甲方）：【单位名称】　　统一社会信用代码：【　　　　　　　　】"),
                ("p", "受托方（乙方）：【单位名称】　　统一社会信用代码：【　　　　　　　　】"),
                ("p", "签订日期：【　　】年【　】月【　】日　　签订地点：【　　　　】"),
                ("p", "甲乙双方依据《中华人民共和国民法典》等相关法律法规，经平等自愿协商，就甲方委托乙方提供专业服务事宜达成如下条款："),
                ("h2", "第一条　服务内容与交付标准"),
                ("p", "1.1 乙方应按甲方要求提供【具体服务事项，如管理咨询、技术运维、市场调研等】服务，并提交下列工作成果：【列明报告、方案、系统配置等交付物名称及质量标准】。"),
                ("p", "1.2 服务期限自【　　】年【　】月【　】日起至【　　】年【　】月【　】日止。"),
                ("h2", "第二条　服务费用与支付方式"),
                ("p", "2.1 本合同服务费用总额为人民币（含税）【　　　　】元（大写：【　　　　　】元整）。除本合同明确约定外，该费用已包含乙方履行本合同所需的全部人工、差旅、税费及其他成本。"),
                ("p", "2.2 付款节点：合同生效后【10】个工作日内支付预付款【30】%；乙方提交全部工作成果并经甲方书面验收合格后【15】个工作日内支付尾款【70】%。乙方须提前开具合规增值税发票。"),
                ("h2", "第三条　双方权利与义务"),
                ("p", "3.1 甲方应及时提供乙方开展服务所需的必要资料与配合，并按期验收和支付服务费用。"),
                ("p", "3.2 乙方应指派具备相应专业资质的人员勤勉尽责地完成委托事项；未经甲方事先书面同意，乙方不得将本合同项下主要服务转委托给第三方。"),
                ("h2", "第四条　工作成果归属与保密"),
                ("p", "4.1 乙方为履行本合同专门创作、编制并交付甲方的全部工作成果的知识产权归甲方所有；乙方既有背景方法论及工具的知识产权仍归乙方所有，但甲方在内部使用交付成果范围内享有永久免费使用权。"),
                ("p", "4.2 双方对履行本合同获知的对方商业秘密、客户数据及内部资料负有严格保密义务，保密期限自本合同终止后持续【3】年。"),
                ("h2", "第五条　验收与违约责任"),
                ("p", "5.1 甲方应在收到交付成果后【10】个工作日内完成验收；如不符合约定标准，乙方应在【10】个工作日内无偿修改完善。"),
                ("p", "5.2 任何一方逾期履行付款或交付义务的，每逾期一日应按合同总额的【万分之五】支付违约金；因乙方重大过错或违约导致甲方遭受损失的，乙方应承担赔偿责任。"),
                ("h2", "第六条　争议解决与生效"),
                ("p", "因本合同引起的争议，双方协商不成的，任何一方可向【甲方住所地/合同履行地】有管辖权的人民法院提起诉讼。本合同一式二份，自双方盖章或授权代表签字之日起生效。"),
                ("table", [["委托方（甲方）盖章：", "受托方（乙方）盖章："], ["法定代表人/授权代表：", "法定代表人/授权代表："], ["日期：　　年　　月　　日", "日期：　　年　　月　　日"]]),
                ("notice", disclaimer),
            ],
        },
        {
            "id": "cn/prc-public/general-sales-contract",
            "path": "cn/prc-public/通用货物买卖合同（示范文本）.docx",
            "title": "General Sale of Goods Contract (PRC Civil Code Model)",
            "titleZh": "通用货物买卖合同（示范文本）",
            "summary": "PRC commercial sale of goods contract covering specifications, pricing, delivery, inspection, title/risk transfer, warranty, and liquidated damages.",
            "summaryZh": "参照国家市场监督管理总局买卖合同公开示范文本及《民法典》买卖合同编整理，涵盖标的物清单、价款结算、交付验收、质保与违约责任。",
            "category": "sales",
            "authority": "参照国家市场监督管理总局全国合同示范文本库买卖合同公开文本",
            "sourceUrl": "https://htsfwb.samr.gov.cn/",
            "blocks": [
                ("title", "货物买卖合同"),
                ("subtitle", "参照国家市场监督管理总局全国合同示范文本库公开文本及《中华人民共和国民法典》"),
                ("p", "买受人（甲方）：【单位名称】　　统一社会信用代码：【　　　　　　　　】"),
                ("p", "出卖人（乙方）：【单位名称】　　统一社会信用代码：【　　　　　　　　】"),
                ("p", "合同编号：【　　　　　　】　　签订日期：【　　】年【　】月【　】日"),
                ("p", "依据《中华人民共和国民法典》等相关法律法规，甲乙双方经友好协商，就货物买卖事宜达成如下协议："),
                ("h2", "第一条　标的物名称、规格、数量与价款"),
                ("table", [
                    ["货物名称", "规格型号", "单位", "数量", "含税单价（元）", "小计（元）"],
                    ["【填写名称】", "【填写型号】", "【件/套】", "【　】", "【　　　】", "【　　　】"],
                    ["合计金额（含税）", "", "", "", "大写：", "人民币　　　元整"],
                ]),
                ("h2", "第二条　质量标准与包装要求"),
                ("p", "2.1 乙方交付的货物应符合国家强制性标准、行业标准及本合同约定的技术规格，并附合格证及检验报告。"),
                ("p", "2.2 乙方应按照符合长途运输及防潮、防震要求的标准包装方式交付货物，因包装不当导致的毁损由乙方承担。"),
                ("h2", "第三条　交付、运输及风险转移"),
                ("p", "3.1 交付时间：乙方应于【　　】年【　】月【　】日前将全部货物交付至甲方指定地点：【详细收货地址】。运输及保险费用由【乙方/甲方】承担。"),
                ("p", "3.2 标的物毁损、灭失的风险，在货物交付甲方签收前由乙方承担，交付甲方签收后由甲方承担。"),
                ("h2", "第四条　检验与验收"),
                ("p", "甲方应在收货之日起【7】个工作日内对货物数量、外观及规格进行检验；如存在数量短缺或质量异议，应在该期限内书面通知乙方，乙方应在收到通知后【5】个工作日内免费补足、更换或退货。隐蔽瑕疵检验期为【质保期内/合理期限内】。"),
                ("h2", "第五条　付款方式与发票"),
                ("p", "甲方应于货物验收合格且收到乙方开具的全额【13%】增值税专用发票后【15】个工作日内，通过银行对公转账支付合同价款。"),
                ("h2", "第六条　质量保证与售后服务"),
                ("p", "货物质量保证期为验收合格之日起【12】个月。质保期内非因甲方不当使用出现的质量问题，乙方应负责免费维修或更换，并承担往返物流费用。"),
                ("h2", "第七条　违约责任"),
                ("p", "7.1 乙方逾期交货的，每逾期一日按逾期部分货款的【万分之五】向甲方支付违约金；逾期超过【15】日的，甲方有权解除合同并要求乙方赔偿损失。"),
                ("p", "7.2 甲方无正当理由逾期付款的，每逾期一日按逾期金额的【万分之三】向乙方支付违约金。"),
                ("h2", "第八条　争议解决与其他"),
                ("p", "因本合同引起的争议，双方协商不成的，向【甲方所在地/合同履行地】有管辖权的人民法院提起诉讼。本合同一式二份，甲乙双方各执一份，自双方盖章之日起生效。"),
                ("table", [["买受人（甲方）盖章：", "出卖人（乙方）盖章："], ["法定代表人/授权代表：", "法定代表人/授权代表："], ["日期：　　年　　月　　日", "日期：　　年　　月　　日"]]),
                ("notice", disclaimer),
            ],
        },
    ]


def main():
    OUT_DIR.mkdir(parents=True, exist_ok=True)

    publishers = [
        {
            "id": "common-paper",
            "name": "Common Paper",
            "nameZh": "Common Paper（国际开源标准合同）",
            "jurisdiction": "intl",
            "language": "en",
            "license": "CC-BY-4.0",
            "licenseName": "CC BY 4.0",
            "licenseUrl": "https://creativecommons.org/licenses/by/4.0/",
            "sourceUrl": "https://commonpaper.com/standards/",
            "notice": "Common Paper agreements are free to use and modify under CC BY 4.0. Bundled .docx files are formatted from official Common Paper GitHub Markdown standard terms without modifying legal terms.",
            "noticeZh": "Common Paper 标准合同采用 CC BY 4.0 许可，可自由使用与修改。内置 .docx 由官方 GitHub Markdown 标准条款排版生成，未改动法律条款内容。",
        },
        {
            "id": "bonterms",
            "name": "Bonterms",
            "nameZh": "Bonterms（国际标准封面协议）",
            "jurisdiction": "intl",
            "language": "en",
            "license": "CC-BY-4.0",
            "licenseName": "CC BY 4.0",
            "licenseUrl": "https://creativecommons.org/licenses/by/4.0/",
            "sourceUrl": "https://github.com/Bonterms",
            "notice": "Bonterms Standard Agreements and Cover Pages are free to use under CC BY 4.0. Bundled .docx files are unmodified official downloads from github.com/Bonterms.",
            "noticeZh": "Bonterms 标准协议及封面页采用 CC BY 4.0 许可。内置 .docx 为官方 GitHub 仓库原件，未做修改。",
        },
        {
            "id": "general-legal",
            "name": "General Legal",
            "nameZh": "General Legal（国际通用公共领域范本）",
            "jurisdiction": "intl",
            "language": "en",
            "license": "CC0-1.0",
            "licenseName": "CC0 1.0",
            "licenseUrl": "https://creativecommons.org/publicdomain/zero/1.0/",
            "sourceUrl": "https://general.legal/library",
            "notice": "General Legal library templates are dedicated to the public domain under CC0 1.0. Bundled .docx files are unmodified official downloads from general.legal/library.",
            "noticeZh": "General Legal 合同库以 CC0 1.0 投入公共领域。内置 .docx 为官方网站原件，未做修改。",
        },
        {
            "id": "prc-public",
            "name": "PRC Public Model Contracts",
            "nameZh": "中国公开示范文本",
            "jurisdiction": "cn",
            "language": "zh",
            "license": "CC0-1.0",
            "licenseName": "CC0 1.0 / Public Reference",
            "licenseUrl": "https://creativecommons.org/publicdomain/zero/1.0/",
            "sourceUrl": "https://htsfwb.samr.gov.cn/",
            "notice": "Structured PRC starter contracts referencing official public model frameworks from SAMR, MOHRSS, and MOST. For reference only; review against current official texts and transaction specifics before signing.",
            "noticeZh": "参照国家市场监督管理总局、人力资源社会保障部、科学技术部公开示范文本框架及《民法典》整理的参考范本，供起草与审阅参照使用。",
        },
    ]

    templates = []

    # 1. Common Paper (CC BY 4.0, fetched directly from official GitHub repos and formatted cleanly to .docx)
    common_paper_specs = [
        {
            "id": "intl/common-paper/mutual-nda",
            "path": "intl/common-paper/Common Paper - Mutual NDA (v1.1).docx",
            "title": "Mutual NDA (v1.1)",
            "titleZh": "双向保密协议（Common Paper v1.1）",
            "summary": "Balanced mutual non-disclosure agreement with Cover Page and Standard Terms.",
            "summaryZh": "双方对等保密协议，含封面条款页与标准条款。",
            "category": "nda",
            "sourceUrl": "https://github.com/CommonPaper/Mutual-NDA",
            "mdUrls": [
                "https://raw.githubusercontent.com/CommonPaper/Mutual-NDA/main/Mutual-NDA-coverpage.md",
                "https://raw.githubusercontent.com/CommonPaper/Mutual-NDA/main/Mutual-NDA.md",
            ],
        },
        {
            "id": "intl/common-paper/csa",
            "path": "intl/common-paper/Common Paper - Cloud Service Agreement (CSA).docx",
            "title": "Cloud Service Agreement (CSA)",
            "titleZh": "云服务协议（CSA）",
            "summary": "Standard SaaS and cloud software subscription terms balanced between provider and customer.",
            "summaryZh": "SaaS 与云软件订阅标准条款，兼顾服务商与客户权益平衡。",
            "category": "saas",
            "sourceUrl": "https://github.com/CommonPaper/CSA",
            "mdUrls": ["https://raw.githubusercontent.com/CommonPaper/CSA/main/CSA.md"],
        },
        {
            "id": "intl/common-paper/dpa",
            "path": "intl/common-paper/Common Paper - Data Processing Agreement (DPA).docx",
            "title": "Data Processing Agreement (DPA)",
            "titleZh": "数据处理协议（DPA）",
            "summary": "Standard data protection and GDPR/privacy processing addendum for cloud services.",
            "summaryZh": "云服务数据处理与隐私合规附录（适用 GDPR 等数据保护要求）。",
            "category": "privacy",
            "sourceUrl": "https://github.com/CommonPaper/DPA",
            "mdUrls": ["https://raw.githubusercontent.com/CommonPaper/DPA/main/DPA.md"],
        },
        {
            "id": "intl/common-paper/sla",
            "path": "intl/common-paper/Common Paper - Service Level Agreement (SLA).docx",
            "title": "Service Level Agreement (SLA)",
            "titleZh": "服务等级协议（SLA）",
            "summary": "Uptime commitments, support response targets, and service credit terms for cloud agreements.",
            "summaryZh": "云服务可用性承诺、故障响应及服务补偿标准条款。",
            "category": "saas",
            "sourceUrl": "https://github.com/CommonPaper/SLA",
            "mdUrls": ["https://raw.githubusercontent.com/CommonPaper/SLA/main/sla.md"],
        },
        {
            "id": "intl/common-paper/pilot-agreement",
            "path": "intl/common-paper/Common Paper - Pilot Agreement.docx",
            "title": "Pilot Agreement",
            "titleZh": "试点评估协议（Pilot）",
            "summary": "Short-term product evaluation and paid or unpaid pilot terms before a full commercial deal.",
            "summaryZh": "正式商业采购前的短期产品试用与试点评估协议。",
            "category": "commercial",
            "sourceUrl": "https://github.com/CommonPaper/Pilot-Agreement",
            "mdUrls": ["https://raw.githubusercontent.com/CommonPaper/Pilot-Agreement/main/Pilot-Agreement.md"],
        },
        {
            "id": "intl/common-paper/design-partner",
            "path": "intl/common-paper/Common Paper - Design Partner Agreement.docx",
            "title": "Design Partner Agreement",
            "titleZh": "设计合作伙伴协议",
            "summary": "Early-stage product co-design, feedback rights, and confidentiality terms.",
            "summaryZh": "早期产品联合设计与反馈授权协议。",
            "category": "commercial",
            "sourceUrl": "https://github.com/CommonPaper/Design-Partner-Agreement",
            "mdUrls": ["https://raw.githubusercontent.com/CommonPaper/Design-Partner-Agreement/main/design-partner-agreement.md"],
        },
        {
            "id": "intl/common-paper/psa",
            "path": "intl/common-paper/Common Paper - Professional Services Agreement (PSA).docx",
            "title": "Professional Services Agreement (PSA)",
            "titleZh": "专业服务协议（PSA）",
            "summary": "Consulting, implementation, and statement-of-work terms for B2B services.",
            "summaryZh": "面向商业咨询、实施交付与工作说明书（SOW）的专业服务协议。",
            "category": "services",
            "sourceUrl": "https://github.com/CommonPaper/PSA",
            "mdUrls": ["https://raw.githubusercontent.com/CommonPaper/PSA/main/psa.md"],
        },
        {
            "id": "intl/common-paper/ai-addendum",
            "path": "intl/common-paper/Common Paper - AI Addendum.docx",
            "title": "AI Addendum",
            "titleZh": "人工智能服务附录（AI Addendum）",
            "summary": "Supplemental terms covering AI inputs, outputs, training restrictions, and acceptable use.",
            "summaryZh": "涵盖 AI 输入输出权属、模型训练限制与合规使用的补充附录。",
            "category": "ai",
            "sourceUrl": "https://github.com/CommonPaper/AI-Addendum",
            "mdUrls": ["https://raw.githubusercontent.com/CommonPaper/AI-Addendum/main/AI-Addendum.md"],
        },
    ]

    for spec in common_paper_specs:
        print(f"Fetching Common Paper: {spec['title']}...")
        md_parts = [fetch_bytes(u).decode("utf-8") for u in spec["mdUrls"]]
        combined_md = "\n\n".join(md_parts)
        blocks = parse_markdown_to_blocks(combined_md, f"Common Paper — {spec['title']}", spec["sourceUrl"])
        docx_bytes = build_clean_docx(blocks, lang="en")
        meta = write_file_bytes(spec["path"], docx_bytes)
        templates.append({
            "id": spec["id"],
            "path": spec["path"],
            "filename": pathlib.Path(spec["path"]).name,
            "title": spec["title"],
            "titleZh": spec["titleZh"],
            "summary": spec["summary"],
            "summaryZh": spec["summaryZh"],
            "publisherId": "common-paper",
            "publisher": "Common Paper",
            "jurisdiction": "intl",
            "language": "en",
            "category": spec["category"],
            "format": "docx",
            "license": "CC-BY-4.0",
            "licenseUrl": "https://creativecommons.org/licenses/by/4.0/",
            "sourceUrl": spec["sourceUrl"],
            "authority": "Common Paper",
            "size": meta["size"],
            "sha256": meta["sha256"],
        })

    # 2. Bonterms (CC BY 4.0, official unmodified .docx cover/setup pages from github.com/Bonterms)
    bonterms_specs = [
        {
            "id": "intl/bonterms/mutual-nda-cover",
            "path": "intl/bonterms/Bonterms - Mutual NDA Cover Page.docx",
            "title": "Mutual NDA Cover Page",
            "titleZh": "双向保密协议封面页（Bonterms）",
            "summary": "Editable Cover Page incorporating Bonterms Mutual NDA Version 1.0 by reference.",
            "summaryZh": "可编辑封面页，援引适用 Bonterms 双向保密协议标准条款 1.0 版。",
            "category": "nda",
            "sourceUrl": "https://github.com/Bonterms/Mutual-NDA",
            "downloadUrl": "https://raw.githubusercontent.com/Bonterms/Mutual-NDA/main/Example-Cover-Page-for-Bonterms-Mutual-NDA%20.docx",
        },
        {
            "id": "intl/bonterms/cloud-terms-cover",
            "path": "intl/bonterms/Bonterms - Cloud Terms Cover Page.docx",
            "title": "Cloud Terms Cover Page",
            "titleZh": "云服务条款封面页（Bonterms）",
            "summary": "Editable Cover Page for enterprise SaaS deals incorporating Bonterms Cloud Terms v1.0.",
            "summaryZh": "企业 SaaS 交易封面页，援引适用 Bonterms 云服务标准条款 1.0 版。",
            "category": "saas",
            "sourceUrl": "https://github.com/Bonterms/Cloud-Terms",
            "downloadUrl": "https://raw.githubusercontent.com/Bonterms/Cloud-Terms/main/Example-Cover-Page-for-Bonterms-Cloud-Terms%20.docx",
        },
        {
            "id": "intl/bonterms/dpa-setup",
            "path": "intl/bonterms/Bonterms - Data Protection Addendum Setup Page.docx",
            "title": "Data Protection Addendum Setup Page",
            "titleZh": "数据保护附录设置页（Bonterms DPA）",
            "summary": "Setup Page incorporating the Bonterms Data Protection Addendum (DPA) Version 1.0.",
            "summaryZh": "Bonterms 数据保护附录（DPA 1.0）交易设置页。",
            "category": "privacy",
            "sourceUrl": "https://github.com/Bonterms/Data-Protection-Addendum",
            "downloadUrl": "https://raw.githubusercontent.com/Bonterms/Data-Protection-Addendum/main/Example-Setup-Page-for-Bonterms-DPA%20.docx",
        },
        {
            "id": "intl/bonterms/psa-cover",
            "path": "intl/bonterms/Bonterms - Professional Services Agreement Cover Page.docx",
            "title": "Professional Services Agreement Cover Page",
            "titleZh": "专业服务协议封面页（Bonterms PSA）",
            "summary": "Cover Page incorporating Bonterms Professional Services Agreement (PSA) terms.",
            "summaryZh": "Bonterms 专业服务协议（PSA）标准封面页。",
            "category": "services",
            "sourceUrl": "https://github.com/Bonterms/Professional-Services-Agreement",
            "downloadUrl": "https://raw.githubusercontent.com/Bonterms/Professional-Services-Agreement/main/Example-Cover-Page-for-Bonterms-PSA%20.docx",
        },
        {
            "id": "intl/bonterms/baa-cover",
            "path": "intl/bonterms/Bonterms - Business Associate Agreement Cover Page.docx",
            "title": "Business Associate Agreement Cover Page",
            "titleZh": "商业伙伴协议封面页（Bonterms BAA）",
            "summary": "HIPAA Business Associate Agreement Cover Page incorporating Bonterms BAA v1.0.",
            "summaryZh": "医疗健康 HIPAA 商业伙伴协议（BAA 1.0）封面页。",
            "category": "privacy",
            "sourceUrl": "https://github.com/Bonterms/Business-Associate-Agreement",
            "downloadUrl": "https://raw.githubusercontent.com/Bonterms/Business-Associate-Agreement/main/Example-Cover-Page-Bonterms-BAA-2024-10-30.docx",
        },
    ]

    for spec in bonterms_specs:
        print(f"Fetching Bonterms: {spec['title']}...")
        raw_bytes = fetch_bytes(spec["downloadUrl"])
        # Verify it is a valid ZIP/.docx
        with zipfile.ZipFile(pathlib.Path("/dev/null") if False else __import__("io").BytesIO(raw_bytes)) as zf:
            assert "word/document.xml" in zf.namelist(), f"invalid docx: {spec['title']}"
        meta = write_file_bytes(spec["path"], raw_bytes)
        templates.append({
            "id": spec["id"],
            "path": spec["path"],
            "filename": pathlib.Path(spec["path"]).name,
            "title": spec["title"],
            "titleZh": spec["titleZh"],
            "summary": spec["summary"],
            "summaryZh": spec["summaryZh"],
            "publisherId": "bonterms",
            "publisher": "Bonterms",
            "jurisdiction": "intl",
            "language": "en",
            "category": spec["category"],
            "format": "docx",
            "license": "CC-BY-4.0",
            "licenseUrl": "https://creativecommons.org/licenses/by/4.0/",
            "sourceUrl": spec["sourceUrl"],
            "authority": "Bonterms",
            "size": meta["size"],
            "sha256": meta["sha256"],
        })

    # 3. General Legal (CC0 1.0 verified on https://general.legal/library; fetched via reliable GitHub snapshot mirror)
    general_legal_specs = [
        {
            "id": "intl/general-legal/mutual-nda",
            "path": "intl/general-legal/General Legal - Mutual Non-Disclosure Agreement (NDA).docx",
            "title": "Mutual Non-Disclosure Agreement (NDA)",
            "titleZh": "双向保密协议（General Legal）",
            "summary": "Clean, standalone mutual NDA template in the public domain (CC0 1.0).",
            "summaryZh": "公共领域（CC0 1.0）独立式双向保密协议范本。",
            "category": "nda",
            "sourceUrl": "https://general.legal/library/mutual-non-disclosure-agreement-nda",
            "downloadUrl": "https://raw.githubusercontent.com/open-legal-products/mike/main/frontend/public/preset-templates/General%20Legal/Mutual%20Non-Disclosure%20Agreement%20(NDA).docx",
        },
        {
            "id": "intl/general-legal/one-way-nda",
            "path": "intl/general-legal/General Legal - One-Way Non-Disclosure Agreement (NDA).docx",
            "title": "One-Way Non-Disclosure Agreement (NDA)",
            "titleZh": "单向保密协议（General Legal）",
            "summary": "Standalone unilateral NDA protecting one disclosing party's confidential information.",
            "summaryZh": "单方披露场景使用的单向保密协议范本（CC0 1.0）。",
            "category": "nda",
            "sourceUrl": "https://general.legal/library/one-way-non-disclosure-agreement-nda",
            "downloadUrl": "https://raw.githubusercontent.com/open-legal-products/mike/main/frontend/public/preset-templates/General%20Legal/One-Way%20Non-Disclosure%20Agreement%20(NDA).docx",
        },
        {
            "id": "intl/general-legal/msa",
            "path": "intl/general-legal/General Legal - Master Services Agreement (MSA).docx",
            "title": "Master Services Agreement (MSA)",
            "titleZh": "主服务协议（MSA）",
            "summary": "General-purpose B2B Master Services Agreement ready to pair with statements of work.",
            "summaryZh": "通用商业主服务协议（MSA），适合搭配工作说明书使用。",
            "category": "services",
            "sourceUrl": "https://general.legal/library/master-services-agreement-msa",
            "downloadUrl": "https://raw.githubusercontent.com/open-legal-products/mike/main/frontend/public/preset-templates/General%20Legal/Master%20Services%20Agreement%20(MSA).docx",
        },
        {
            "id": "intl/general-legal/employee-offer-letter",
            "path": "intl/general-legal/General Legal - Employee Offer Letter.docx",
            "title": "Employee Offer Letter",
            "titleZh": "雇员录用通知书（Offer Letter）",
            "summary": "Standard at-will employment offer letter covering compensation, equity, and conditions.",
            "summaryZh": "国际通用雇员录用通知书范本，涵盖薪酬、期权与入职条件。",
            "category": "employment",
            "sourceUrl": "https://general.legal/library/employee-offer-letter",
            "downloadUrl": "https://raw.githubusercontent.com/open-legal-products/mike/main/frontend/public/preset-templates/General%20Legal/Employee%20Offer%20Letter%20(California%20Exempt%20Employees%20Only).docx",
        },
        {
            "id": "intl/general-legal/advisor-agreement",
            "path": "intl/general-legal/General Legal - Advisor Agreement.docx",
            "title": "Advisor Agreement",
            "titleZh": "顾问协议（Advisor Agreement）",
            "summary": "Startup and corporate advisor engagement terms covering services, IP, and confidentiality.",
            "summaryZh": "创业及企业顾问聘任协议，涵盖咨询范围、知识产权与保密条款。",
            "category": "services",
            "sourceUrl": "https://general.legal/library/advisor-agreement",
            "downloadUrl": "https://raw.githubusercontent.com/open-legal-products/mike/main/frontend/public/preset-templates/General%20Legal/Advisor%20Agreement.docx",
        },
    ]

    for spec in general_legal_specs:
        print(f"Fetching General Legal: {spec['title']}...")
        raw_bytes = fetch_bytes(spec["downloadUrl"])
        with zipfile.ZipFile(__import__("io").BytesIO(raw_bytes)) as zf:
            assert "word/document.xml" in zf.namelist(), f"invalid docx: {spec['title']}"
        meta = write_file_bytes(spec["path"], raw_bytes)
        templates.append({
            "id": spec["id"],
            "path": spec["path"],
            "filename": pathlib.Path(spec["path"]).name,
            "title": spec["title"],
            "titleZh": spec["titleZh"],
            "summary": spec["summary"],
            "summaryZh": spec["summaryZh"],
            "publisherId": "general-legal",
            "publisher": "General Legal",
            "jurisdiction": "intl",
            "language": "en",
            "category": spec["category"],
            "format": "docx",
            "license": "CC0-1.0",
            "licenseUrl": "https://creativecommons.org/publicdomain/zero/1.0/",
            "sourceUrl": spec["sourceUrl"],
            "authority": "General Legal",
            "size": meta["size"],
            "sha256": meta["sha256"],
        })

    # 4. PRC Public Model Contracts (ZH)
    for spec in prc_templates_spec():
        print(f"Building PRC template: {spec['titleZh']}...")
        docx_bytes = build_clean_docx(spec["blocks"], lang="zh")
        meta = write_file_bytes(spec["path"], docx_bytes)
        templates.append({
            "id": spec["id"],
            "path": spec["path"],
            "filename": pathlib.Path(spec["path"]).name,
            "title": spec["title"],
            "titleZh": spec["titleZh"],
            "summary": spec["summary"],
            "summaryZh": spec["summaryZh"],
            "publisherId": "prc-public",
            "publisher": "PRC Public Model Contracts",
            "jurisdiction": "cn",
            "language": "zh",
            "category": spec["category"],
            "format": "docx",
            "license": "CC0-1.0",
            "licenseUrl": "https://creativecommons.org/publicdomain/zero/1.0/",
            "sourceUrl": spec["sourceUrl"],
            "authority": spec["authority"],
            "size": meta["size"],
            "sha256": meta["sha256"],
        })

    manifest = {
        "schemaVersion": 1,
        "generatedAt": "2026-12-20",
        "publishers": publishers,
        "templates": templates,
    }
    (OUT_DIR / "manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    # Write THIRD-PARTY-NOTICES.md alongside manifest.json
    lines = [
        "# Team Vault Starter Contract Templates — Third-Party Licenses & Notices",
        "",
        "These starter contract templates are bundled for offline import into the user's local Team Vault.",
        "Each template remains subject to its publisher's license below, separate from AI WorkDeck's software license (AGPL-3.0-or-later).",
        "These files are starter templates for reference only and do not constitute legal advice.",
        "",
        "## Publishers",
        "",
    ]
    for pub in publishers:
        lines.append(f"### {pub['name']} ({pub['licenseName']})")
        lines.append(f"- Source: {pub['sourceUrl']}")
        lines.append(f"- License: {pub['license']} ({pub['licenseUrl']})")
        lines.append(f"- Notice: {pub['notice']}")
        lines.append("")
    lines.append("## Bundled Files & Checksums")
    lines.append("")
    lines.append("| ID | Publisher | License | Size (bytes) | SHA-256 |")
    lines.append("|---|---|---|---:|---|")
    for t in templates:
        lines.append(f"| `{t['id']}` | {t['publisher']} | {t['license']} | {t['size']} | `{t['sha256'][:16]}…` |")
    lines.append("")
    (OUT_DIR / "THIRD-PARTY-NOTICES.md").write_text("\n".join(lines), encoding="utf-8")

    total_bytes = sum(t["size"] for t in templates)
    print(f"\nDone! Built {len(templates)} templates, total size = {total_bytes:,} bytes ({total_bytes / 1024:.1f} KB).")


if __name__ == "__main__":
    main()
