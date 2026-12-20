#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Build and checksum the bundled Team Vault starter contract template library (EN + ZH).

Usage:
  python3 scripts/build-vault-starter-templates.py

All sources are pinned to exact upstream commit SHAs or official government document IDs:
  - Common Paper (CC-BY-4.0): official GitHub Markdown standard terms at pinned commit SHAs,
    formatted as .docx while preserving full hierarchical clause numbering (1., 1.1, a.) and
    verbatim legal terms; Mutual NDA uses matched v1.0 Cover Page + v1.0 Standard Terms.
  - Bonterms (CC-BY-4.0): unmodified official .docx Cover/Setup Pages from github.com/Bonterms
    at pinned commit SHAs (incorporating separately published Bonterms Standard Terms by reference).
  - General Legal (CC0-1.0): unmodified official .docx originals directly from
    github.com/General-Legal/legal-templates/docx-originals at pinned commit SHA.
  - PRC Official Model Contracts (LicenseRef-PRC-Official-Model): unmodified official .docx
    model contracts downloaded directly from SAMR National Model Contract Library
    (https://htsfwb.samr.gov.cn/), published for public reference under PRC Copyright Law Art. 5(1).
"""

import hashlib
import html
import io
import json
import pathlib
import re
import shutil
import subprocess
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
OUT_DIR = ROOT / "backend/src/main/resources/vault-starter-templates"
FIXED_ZIP_TIME = (2026, 12, 20, 0, 0, 0)


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def fetch_bytes(url: str) -> bytes:
    return subprocess.check_output(
        ["curl", "-fsSL", "--retry", "3", "--retry-delay", "1", "-A", "Mozilla/5.0 (AI-WorkDeck-Starter-Templates/1.0)", url],
        timeout=60,
    )


def xml_escape(text: str) -> str:
    return html.escape(text, quote=False)


def clean_inline_markdown(text: str) -> str:
    """Normalize Common Paper HTML spans while turning <span class="header_3">...</span> into bold."""
    # Bold header_3 spans unless already wrapped in **
    def _bold_h3(m):
        inner = m.group(1).strip()
        if inner.startswith("**") and inner.endswith("**"):
            return inner
        return f"**{inner}**"

    s = re.sub(r'<span[^>]*class="header_3"[^>]*>(.*?)</span>', _bold_h3, text)
    s = re.sub(r'<span[^>]*class="header_2"[^>]*>(.*?)</span>', lambda m: m.group(1).strip(), s)
    s = re.sub(r"</?(?:span|label|br|a|sup|sub|u|ins|del)[^>]*>", "", s)
    # Normalize angle-bracket URLs like <https://...>
    s = re.sub(r"<(https?://[^>]+)>", r"\1", s)

    def _md_link(m):
        lbl, url = m.group(1), m.group(2)
        if lbl.strip().lower() in url.strip().lower():
            return lbl
        return f"{lbl} ({url})"

    s = re.sub(r"\[([^\]]+)\]\((https?://[^)]+)\)", _md_link, s)
    s = s.replace("\\|", "|").replace("\\*", "*")
    # Collapse double spaces after bold clause lead-ins cleanly to single space
    s = re.sub(r"\s{2,}", " ", s)
    return s.strip()


def build_clean_docx(blocks) -> bytes:
    """Create a deterministic, LibreOffice/Word/POI-clean English .docx with hierarchical clause blocks.

    Supported block kinds:
      ("title", text)
      ("h1", text)
      ("h2", text)
      ("h3", text)
      ("p", text)
      ("clause0", (num_label, text))   # top-level clause e.g. "1."
      ("clause1", (num_label, text))   # second-level clause e.g. "1.1"
      ("clause2", (num_label, text))   # third-level sub-clause e.g. "a."
      ("clause3", (num_label, text))   # fourth-level sub-clause e.g. "(i)"
      ("bullet", text)
      ("table", [[cell, ...], ...])
      ("notice", text)
    """
    ascii_font = "Calibri"
    east_asia_font = "Calibri"

    def rfonts():
        return f'<w:rFonts w:ascii="{ascii_font}" w:hAnsi="{ascii_font}" w:eastAsia="{east_asia_font}" w:cs="{ascii_font}"/>'

    def inline_runs(text: str, size_half_pt: int = 21, color: str | None = None,
                    base_bold: bool = False, italic: bool = False) -> str:
        cleaned = clean_inline_markdown(text)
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
            rpr = [rfonts(), f'<w:sz w:val="{size_half_pt}"/>', f'<w:szCs w:val="{size_half_pt}"/>']
            if b:
                rpr.append("<w:b/><w:bCs/>")
            if it:
                rpr.append("<w:i/><w:iCs/>")
            if color:
                rpr.append(f'<w:color w:val="{color}"/>')
            out.append(f'<w:r><w:rPr>{"".join(rpr)}</w:rPr><w:t xml:space="preserve">{xml_escape(t)}</w:t></w:r>')
        return "".join(out)

    def clause_para(left_twips: int, hanging_twips: int, label: str, text: str, bold_label: bool = True) -> str:
        lbl_runs = inline_runs(label, size_half_pt=21, color="111827", base_bold=bold_label)
        sep_run = f'<w:r><w:rPr>{rfonts()}<w:sz w:val="21"/><w:szCs w:val="21"/></w:rPr><w:t xml:space="preserve"> </w:t></w:r>'
        txt_runs = inline_runs(text, size_half_pt=21, color="1F2937")
        return (
            f'<w:p><w:pPr><w:ind w:left="{left_twips}" w:hanging="{hanging_twips}"/>'
            f'<w:spacing w:before="40" w:after="100" w:line="300" w:lineRule="auto"/></w:pPr>'
            f'{lbl_runs}{sep_run}{txt_runs}</w:p>'
        )

    body_xml = []
    for kind, payload in blocks:
        if kind == "title":
            body_xml.append(
                f'<w:p><w:pPr><w:spacing w:before="0" w:after="160" w:line="320" w:lineRule="auto"/></w:pPr>'
                f'{inline_runs(payload, size_half_pt=32, color="111827", base_bold=True)}</w:p>'
            )
        elif kind == "h1":
            body_xml.append(
                f'<w:p><w:pPr><w:keepNext/><w:spacing w:before="240" w:after="100" w:line="300" w:lineRule="auto"/></w:pPr>'
                f'{inline_runs(payload, size_half_pt=26, color="111827", base_bold=True)}</w:p>'
            )
        elif kind == "h2":
            body_xml.append(
                f'<w:p><w:pPr><w:keepNext/><w:spacing w:before="220" w:after="90" w:line="280" w:lineRule="auto"/></w:pPr>'
                f'{inline_runs(payload, size_half_pt=23, color="111827", base_bold=True)}</w:p>'
            )
        elif kind == "h3":
            body_xml.append(
                f'<w:p><w:pPr><w:keepNext/><w:spacing w:before="140" w:after="60" w:line="276" w:lineRule="auto"/></w:pPr>'
                f'{inline_runs(payload, size_half_pt=21, color="1F2937", base_bold=True)}</w:p>'
            )
        elif kind == "clause0":
            body_xml.append(clause_para(360, 360, payload[0], payload[1], bold_label=True))
        elif kind == "clause1":
            body_xml.append(clause_para(560, 420, payload[0], payload[1], bold_label=True))
        elif kind == "clause2":
            body_xml.append(clause_para(920, 320, payload[0], payload[1], bold_label=False))
        elif kind == "clause3":
            body_xml.append(clause_para(1240, 320, payload[0], payload[1], bold_label=False))
        elif kind == "bullet":
            body_xml.append(
                f'<w:p><w:pPr><w:ind w:left="420" w:hanging="220"/><w:spacing w:before="20" w:after="80" w:line="300" w:lineRule="auto"/></w:pPr>'
                f'{inline_runs("•  " + payload, size_half_pt=21, color="1F2937")}</w:p>'
            )
        elif kind == "notice":
            body_xml.append(
                f'<w:p><w:pPr><w:pBdr><w:top w:val="single" w:sz="4" w:space="8" w:color="D1D5DB"/></w:pBdr>'
                f'<w:spacing w:before="240" w:after="80" w:line="260" w:lineRule="auto"/></w:pPr>'
                f'{inline_runs(payload, size_half_pt=18, color="6B7280", italic=True)}</w:p>'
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
            body_xml.append(
                f'<w:p><w:pPr><w:spacing w:before="20" w:after="110" w:line="300" w:lineRule="auto"/></w:pPr>'
                f'{inline_runs(payload, size_half_pt=21, color="1F2937")}</w:p>'
            )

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
        f'{rfonts()}<w:sz w:val="21"/><w:szCs w:val="21"/>'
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


def parse_common_paper_markdown_to_blocks(md_text: str, title: str, source_url: str, commit_sha: str) -> list:
    """Convert official Common Paper Markdown to structured blocks preserving exact hierarchical clause numbers."""
    blocks = [("title", title)]
    lines = md_text.replace("\r\n", "\n").split("\n")
    i = 0
    sec0 = 0
    sec1 = 0
    alpha2 = 0

    def is_list_or_block_start(raw_line: str) -> bool:
        s = raw_line.lstrip(" ")
        if not s:
            return True
        if s.startswith(("#", "|", "> ")):
            return True
        if re.match(r"^(?:[-*]|\d+\.|[a-z]\.)\s+", s):
            return True
        return False

    while i < len(lines):
        raw = lines[i].rstrip()
        stripped = raw.strip()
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

        # Headings
        if stripped.startswith("### "):
            blocks.append(("h3", stripped[4:].strip()))
            i += 1
            continue
        if stripped.startswith("## "):
            blocks.append(("h2", stripped[3:].strip()))
            i += 1
            continue
        if stripped.startswith("# "):
            heading = stripped[2:].strip()
            if heading.lower() != title.lower():
                blocks.append(("h1", heading))
            i += 1
            continue

        # Indented / top-level numbered or lettered clauses
        indent = len(raw) - len(raw.lstrip(" "))
        m_num = re.match(r"^(\d+)\.\s+(.*)$", stripped)
        m_alpha = re.match(r"^([a-z])\.\s+(.*)$", stripped)
        m_check = re.match(r"^[-*]\s+\[([ xX])\]\s+(.*)$", stripped)
        m_bul = re.match(r"^[-*]\s+(.*)$", stripped)

        if m_num or m_alpha:
            # Join continuation lines belonging to this list item
            first_rest = m_num.group(2) if m_num else m_alpha.group(2)
            parts = [first_rest]
            while i + 1 < len(lines):
                nxt_raw = lines[i + 1].rstrip()
                if is_list_or_block_start(nxt_raw):
                    break
                parts.append(nxt_raw.strip())
                i += 1
            full_rest = " ".join(parts)

            if indent < 4 and m_num:
                # Top-level section (e.g. "1. <span class='header_2' id='1'>Service</span>")
                id_m = re.search(r'\bid="(\d+)"', full_rest)
                sec0 = int(id_m.group(1)) if id_m else (sec0 + 1 if int(m_num.group(1)) == 1 and sec0 > 0 else int(m_num.group(1)))
                sec1 = 0
                alpha2 = 0
                if 'class="header_2"' in full_rest:
                    blocks.append(("h2", f"{sec0}. {full_rest}"))
                else:
                    blocks.append(("clause0", (f"{sec0}.", full_rest)))
            elif 4 <= indent < 8 and m_num:
                # Second-level clause (e.g. "    1. <span class='header_3' id='2.1'>Restrictions on Customer.</span>")
                id_m = re.search(r'\bid="(\d+\.\d+)"', full_rest)
                sec1 += 1
                alpha2 = 0
                explicit_num = id_m.group(1) if id_m else f"{sec0}.{sec1}"
                blocks.append(("clause1", (explicit_num, full_rest)))
            elif 8 <= indent < 12:
                # Third-level sub-clause (a., b., or 1., 2.)
                if m_alpha:
                    label = f"{m_alpha.group(1)}."
                else:
                    alpha2 += 1
                    label = f"{sec0}.{sec1}.{alpha2}" if sec0 and sec1 else f"{m_num.group(1)}."
                blocks.append(("clause2", (label, full_rest)))
            else:
                # Fourth-level sub-clause (indent >= 12)
                marker = f"{m_alpha.group(1)}." if m_alpha else f"{m_num.group(1)}."
                blocks.append(("clause3", (marker, full_rest)))
            i += 1
            continue

        if m_check:
            box = "[x] " if m_check.group(1) in ("x", "X") else "[ ] "
            blocks.append(("bullet", box + m_check.group(2)))
            i += 1
            continue

        if m_bul:
            parts = [m_bul.group(1)]
            while i + 1 < len(lines):
                nxt_raw = lines[i + 1].rstrip()
                if is_list_or_block_start(nxt_raw):
                    break
                parts.append(nxt_raw.strip())
                i += 1
            if indent >= 8:
                blocks.append(("clause2", ("•", " ".join(parts))))
            else:
                blocks.append(("bullet", " ".join(parts)))
            i += 1
            continue

        if stripped.startswith("> "):
            blocks.append(("p", stripped[2:].strip()))
            i += 1
            continue

        # Regular paragraph
        para = [stripped]
        while i + 1 < len(lines):
            nxt_raw = lines[i + 1].rstrip()
            if is_list_or_block_start(nxt_raw):
                break
            para.append(nxt_raw.strip())
            i += 1
        blocks.append(("p", " ".join(para)))
        i += 1

    blocks.append((
        "notice",
        f"Attribution & License Notice: Published by Common Paper under CC BY 4.0 (https://creativecommons.org/licenses/by/4.0/). "
        f"Upstream source: {source_url} (commit {commit_sha[:12]}). "
        f"Formatted as .docx from official Common Paper Markdown standard terms with explicit hierarchical section numbering preserved. "
        f"Template for reference only; not legal advice."
    ))
    return blocks


def extract_docx_text(raw_bytes: bytes) -> str:
    with zipfile.ZipFile(io.BytesIO(raw_bytes)) as zf:
        assert "word/document.xml" in zf.namelist(), "invalid docx: missing word/document.xml"
        xml = zf.read("word/document.xml").decode("utf-8", "ignore")
    paras = []
    for p in re.findall(r"<w:p\b[^>]*>.*?</w:p>", xml, re.S):
        txt = "".join(html.unescape(t) for t in re.findall(r"<w:t[^>]*>(.*?)</w:t>", p, re.S)).strip()
        if txt:
            paras.append(txt)
    return "\n".join(paras)


def assert_common_paper_hierarchy(name: str, raw_bytes: bytes, expect_multi_level: bool):
    text = extract_docx_text(raw_bytes)
    if expect_multi_level:
        assert re.search(r"(?m)^1\.1\s+", text), f"{name}: missing hierarchical clause 1.1"
        refs = sorted(set(re.findall(r"Sections?\s+(\d+\.\d+)", text)))
        for ref in refs:
            assert re.search(rf"(?m)^{re.escape(ref)}\s+", text), (
                f"{name}: cross-reference 'Section {ref}' has no matching '{ref} ' clause heading!"
            )


def write_file_bytes(rel_path: str, data: bytes) -> dict:
    dst = OUT_DIR / rel_path
    dst.parent.mkdir(parents=True, exist_ok=True)
    dst.write_bytes(data)
    return {"size": len(data), "sha256": sha256_bytes(data)}


def main():
    if OUT_DIR.exists():
        shutil.rmtree(OUT_DIR)
    OUT_DIR.mkdir(parents=True, exist_ok=True)

    publishers = [
        {
            "id": "common-paper",
            "name": "Common Paper",
            "nameKey": "",
            "roleKey": "vault.starterPubRoleCommonPaper",
            "jurisdiction": "intl",
            "language": "en",
            "license": "CC-BY-4.0",
            "licenseLabelKey": "vault.starterLicCcBy4",
            "licenseUrl": "https://creativecommons.org/licenses/by/4.0/",
            "sourceUrl": "https://commonpaper.com/standards/",
            "noticeKey": "vault.starterNoticeCommonPaper",
        },
        {
            "id": "bonterms",
            "name": "Bonterms",
            "nameKey": "",
            "roleKey": "vault.starterPubRoleBonterms",
            "jurisdiction": "intl",
            "language": "en",
            "license": "CC-BY-4.0",
            "licenseLabelKey": "vault.starterLicCcBy4",
            "licenseUrl": "https://creativecommons.org/licenses/by/4.0/",
            "sourceUrl": "https://github.com/Bonterms",
            "noticeKey": "vault.starterNoticeBonterms",
        },
        {
            "id": "general-legal",
            "name": "General Legal",
            "nameKey": "",
            "roleKey": "vault.starterPubRoleGeneralLegal",
            "jurisdiction": "intl",
            "language": "en",
            "license": "CC0-1.0",
            "licenseLabelKey": "vault.starterLicCc0",
            "licenseUrl": "https://creativecommons.org/publicdomain/zero/1.0/",
            "sourceUrl": "https://github.com/General-Legal/legal-templates",
            "noticeKey": "vault.starterNoticeGeneralLegal",
        },
        {
            "id": "prc-samr",
            "name": "SAMR National Model Contract Library",
            "nameKey": "vault.starterPubPrcSamr",
            "roleKey": "vault.starterPubRolePrcSamr",
            "jurisdiction": "cn",
            "language": "zh",
            "license": "LicenseRef-PRC-Official-Model",
            "licenseLabelKey": "vault.starterLicPrcOfficial",
            "licenseUrl": "https://htsfwb.samr.gov.cn/",
            "sourceUrl": "https://htsfwb.samr.gov.cn/National",
            "noticeKey": "vault.starterNoticePrcSamr",
        },
    ]

    templates = []

    # 1. Common Paper (CC-BY-4.0, pinned GitHub commit SHAs, explicit hierarchical clause numbers)
    common_paper_specs = [
        {
            "id": "intl/common-paper/mutual-nda",
            "path": "intl/common-paper/Common Paper - Mutual NDA (v1.0).docx",
            "title": "Mutual NDA (v1.0)",
            "titleKey": "vault.tplCpMutualNdaTitle",
            "summary": "Balanced mutual non-disclosure agreement with matched v1.0 Cover Page and v1.0 Standard Terms.",
            "summaryKey": "vault.tplCpMutualNdaSummary",
            "category": "nda",
            "version": "1.0",
            "commit": "2a3068b6c0ab6015c440f541d5b215bc3ac2f4cb",
            "sourceUrl": "https://github.com/CommonPaper/Mutual-NDA/tree/2a3068b6c0ab6015c440f541d5b215bc3ac2f4cb",
            "multiLevel": False,
            "mdFiles": ["Mutual-NDA-coverpage.md", "Mutual-NDA.md"],
            "repo": "CommonPaper/Mutual-NDA",
        },
        {
            "id": "intl/common-paper/csa",
            "path": "intl/common-paper/Common Paper - Cloud Service Agreement (CSA v3.0).docx",
            "title": "Cloud Service Agreement (CSA v3.0)",
            "titleKey": "vault.tplCpCsaTitle",
            "summary": "Standard SaaS and cloud software subscription terms balanced between provider and customer.",
            "summaryKey": "vault.tplCpCsaSummary",
            "category": "saas",
            "version": "3.0",
            "commit": "3efceb01e3c8bfb7b302a5f34975aa2b084026a3",
            "sourceUrl": "https://github.com/CommonPaper/CSA/tree/3efceb01e3c8bfb7b302a5f34975aa2b084026a3",
            "multiLevel": True,
            "mdFiles": ["CSA.md"],
            "repo": "CommonPaper/CSA",
        },
        {
            "id": "intl/common-paper/dpa",
            "path": "intl/common-paper/Common Paper - Data Processing Agreement (DPA).docx",
            "title": "Data Processing Agreement (DPA)",
            "titleKey": "vault.tplCpDpaTitle",
            "summary": "Standard data protection and GDPR/privacy processing addendum for cloud services.",
            "summaryKey": "vault.tplCpDpaSummary",
            "category": "privacy",
            "version": "1.0",
            "commit": "933e3859045fed255227bd296ac91d506b65bfb7",
            "sourceUrl": "https://github.com/CommonPaper/DPA/tree/933e3859045fed255227bd296ac91d506b65bfb7",
            "multiLevel": True,
            "mdFiles": ["DPA.md"],
            "repo": "CommonPaper/DPA",
        },
        {
            "id": "intl/common-paper/sla",
            "path": "intl/common-paper/Common Paper - Service Level Agreement (SLA v2.0).docx",
            "title": "Service Level Agreement (SLA v2.0)",
            "titleKey": "vault.tplCpSlaTitle",
            "summary": "Uptime commitments, support response targets, and service credit terms for cloud agreements.",
            "summaryKey": "vault.tplCpSlaSummary",
            "category": "saas",
            "version": "2.0",
            "commit": "5b0e6336f058a66c4976d70ecabf1f5fb9ef3af4",
            "sourceUrl": "https://github.com/CommonPaper/SLA/tree/5b0e6336f058a66c4976d70ecabf1f5fb9ef3af4",
            "multiLevel": True,
            "mdFiles": ["sla.md"],
            "repo": "CommonPaper/SLA",
        },
        {
            "id": "intl/common-paper/pilot-agreement",
            "path": "intl/common-paper/Common Paper - Pilot Agreement (v1.1).docx",
            "title": "Pilot Agreement (v1.1)",
            "titleKey": "vault.tplCpPilotTitle",
            "summary": "Short-term product evaluation and pilot terms before a full commercial subscription.",
            "summaryKey": "vault.tplCpPilotSummary",
            "category": "commercial",
            "version": "1.1",
            "commit": "5e7cdd4678cd9d6b3178872cce4a01d632f41f14",
            "sourceUrl": "https://github.com/CommonPaper/Pilot-Agreement/tree/5e7cdd4678cd9d6b3178872cce4a01d632f41f14",
            "multiLevel": True,
            "mdFiles": ["Pilot-Agreement.md"],
            "repo": "CommonPaper/Pilot-Agreement",
        },
        {
            "id": "intl/common-paper/design-partner",
            "path": "intl/common-paper/Common Paper - Design Partner Agreement.docx",
            "title": "Design Partner Agreement",
            "titleKey": "vault.tplCpDesignPartnerTitle",
            "summary": "Early-stage product co-design, feedback rights, and confidentiality terms.",
            "summaryKey": "vault.tplCpDesignPartnerSummary",
            "category": "commercial",
            "version": "1.0",
            "commit": "ea1129ec3599f33e90c32f0f03ee6d016d46ec55",
            "sourceUrl": "https://github.com/CommonPaper/Design-Partner-Agreement/tree/ea1129ec3599f33e90c32f0f03ee6d016d46ec55",
            "multiLevel": True,
            "mdFiles": ["design-partner-agreement.md"],
            "repo": "CommonPaper/Design-Partner-Agreement",
        },
        {
            "id": "intl/common-paper/psa",
            "path": "intl/common-paper/Common Paper - Professional Services Agreement (PSA).docx",
            "title": "Professional Services Agreement (PSA)",
            "titleKey": "vault.tplCpPsaTitle",
            "summary": "Consulting, implementation, and statement-of-work terms for B2B services.",
            "summaryKey": "vault.tplCpPsaSummary",
            "category": "services",
            "version": "1.0",
            "commit": "3fb650a72d229f6d6e6d64abebae5e83c6699535",
            "sourceUrl": "https://github.com/CommonPaper/PSA/tree/3fb650a72d229f6d6e6d64abebae5e83c6699535",
            "multiLevel": True,
            "mdFiles": ["psa.md"],
            "repo": "CommonPaper/PSA",
        },
        {
            "id": "intl/common-paper/ai-addendum",
            "path": "intl/common-paper/Common Paper - AI Addendum (v1.0).docx",
            "title": "AI Addendum (v1.0)",
            "titleKey": "vault.tplCpAiAddendumTitle",
            "summary": "Supplemental terms covering AI inputs, outputs, training restrictions, and acceptable use.",
            "summaryKey": "vault.tplCpAiAddendumSummary",
            "category": "ai",
            "version": "1.0",
            "commit": "6d9b044df73a2477c177e5989fca7f8d27df9387",
            "sourceUrl": "https://github.com/CommonPaper/AI-Addendum/tree/6d9b044df73a2477c177e5989fca7f8d27df9387",
            "multiLevel": True,
            "mdFiles": ["AI-Addendum.md"],
            "repo": "CommonPaper/AI-Addendum",
        },
    ]

    for spec in common_paper_specs:
        print(f"Fetching Common Paper ({spec['commit'][:8]}): {spec['title']}...")
        md_urls = [
            f"https://raw.githubusercontent.com/{spec['repo']}/{spec['commit']}/{fn}"
            for fn in spec["mdFiles"]
        ]
        md_parts = [fetch_bytes(u).decode("utf-8") for u in md_urls]
        combined_md = "\n\n".join(md_parts)
        blocks = parse_common_paper_markdown_to_blocks(
            combined_md, f"Common Paper — {spec['title']}", spec["sourceUrl"], spec["commit"]
        )
        docx_bytes = build_clean_docx(blocks)
        assert_common_paper_hierarchy(spec["title"], docx_bytes, spec["multiLevel"])
        if spec["id"] == "intl/common-paper/mutual-nda":
            nda_txt = extract_docx_text(docx_bytes)
            assert "Version 1.0" in nda_txt and "Version 1.1" not in nda_txt, "Mutual NDA version mismatch!"
        meta = write_file_bytes(spec["path"], docx_bytes)
        templates.append({
            "id": spec["id"],
            "path": spec["path"],
            "filename": pathlib.Path(spec["path"]).name,
            "title": spec["title"],
            "titleKey": spec["titleKey"],
            "summary": spec["summary"],
            "summaryKey": spec["summaryKey"],
            "publisherId": "common-paper",
            "publisher": "Common Paper",
            "authority": "Common Paper",
            "authorityKey": "",
            "jurisdiction": "intl",
            "language": "en",
            "category": spec["category"],
            "format": "docx",
            "version": spec["version"],
            "license": "CC-BY-4.0",
            "licenseLabelKey": "vault.starterLicCcBy4",
            "licenseUrl": "https://creativecommons.org/licenses/by/4.0/",
            "sourceUrl": spec["sourceUrl"],
            "upstreamCommit": spec["commit"],
            "size": meta["size"],
            "sha256": meta["sha256"],
        })

    # 2. Bonterms (CC-BY-4.0, pinned official unmodified .docx Cover/Setup Pages from github.com/Bonterms)
    bonterms_specs = [
        {
            "id": "intl/bonterms/mutual-nda-cover",
            "path": "intl/bonterms/Bonterms - Mutual NDA Cover Page.docx",
            "title": "Mutual NDA Cover Page",
            "titleKey": "vault.tplBtMutualNdaTitle",
            "summary": "Editable Cover Page incorporating the separately published Bonterms Mutual NDA v1.0 Standard Terms by reference.",
            "summaryKey": "vault.tplBtMutualNdaSummary",
            "category": "nda",
            "version": "1.0",
            "commit": "1b6e3a67176d47bbb89633bd4ec2be2c32d6cacf",
            "sourceUrl": "https://github.com/Bonterms/Mutual-NDA/tree/1b6e3a67176d47bbb89633bd4ec2be2c32d6cacf",
            "downloadUrl": "https://raw.githubusercontent.com/Bonterms/Mutual-NDA/1b6e3a67176d47bbb89633bd4ec2be2c32d6cacf/Example-Cover-Page-for-Bonterms-Mutual-NDA%20.docx",
        },
        {
            "id": "intl/bonterms/cloud-terms-cover",
            "path": "intl/bonterms/Bonterms - Cloud Terms Cover Page.docx",
            "title": "Cloud Terms Cover Page",
            "titleKey": "vault.tplBtCloudTermsTitle",
            "summary": "Editable Cover Page incorporating the separately published Bonterms Cloud Terms v1.0 by reference.",
            "summaryKey": "vault.tplBtCloudTermsSummary",
            "category": "saas",
            "version": "1.0",
            "commit": "df13f512c3bd923cc09cc2dae918812f876ea6e9",
            "sourceUrl": "https://github.com/Bonterms/Cloud-Terms/tree/df13f512c3bd923cc09cc2dae918812f876ea6e9",
            "downloadUrl": "https://raw.githubusercontent.com/Bonterms/Cloud-Terms/df13f512c3bd923cc09cc2dae918812f876ea6e9/Example-Cover-Page-for-Bonterms-Cloud-Terms%20.docx",
        },
        {
            "id": "intl/bonterms/dpa-setup",
            "path": "intl/bonterms/Bonterms - Data Protection Addendum Setup Page.docx",
            "title": "Data Protection Addendum Setup Page",
            "titleKey": "vault.tplBtDpaTitle",
            "summary": "Editable Setup Page incorporating the separately published Bonterms Data Protection Addendum v1.0 by reference.",
            "summaryKey": "vault.tplBtDpaSummary",
            "category": "privacy",
            "version": "1.0",
            "commit": "68edf622cc850488492d74df62764ee943ef444a",
            "sourceUrl": "https://github.com/Bonterms/Data-Protection-Addendum/tree/68edf622cc850488492d74df62764ee943ef444a",
            "downloadUrl": "https://raw.githubusercontent.com/Bonterms/Data-Protection-Addendum/68edf622cc850488492d74df62764ee943ef444a/Example-Setup-Page-for-Bonterms-DPA%20.docx",
        },
        {
            "id": "intl/bonterms/psa-cover",
            "path": "intl/bonterms/Bonterms - Professional Services Agreement Cover Page.docx",
            "title": "Professional Services Agreement Cover Page",
            "titleKey": "vault.tplBtPsaTitle",
            "summary": "Editable Cover Page incorporating the separately published Bonterms Professional Services Agreement terms by reference.",
            "summaryKey": "vault.tplBtPsaSummary",
            "category": "services",
            "version": "1.2",
            "commit": "a31fc2a697900e32a0105a6eb469cb4def067e31",
            "sourceUrl": "https://github.com/Bonterms/Professional-Services-Agreement/tree/a31fc2a697900e32a0105a6eb469cb4def067e31",
            "downloadUrl": "https://raw.githubusercontent.com/Bonterms/Professional-Services-Agreement/a31fc2a697900e32a0105a6eb469cb4def067e31/Example-Cover-Page-for-Bonterms-PSA%20.docx",
        },
        {
            "id": "intl/bonterms/baa-cover",
            "path": "intl/bonterms/Bonterms - Business Associate Agreement Cover Page.docx",
            "title": "Business Associate Agreement Cover Page",
            "titleKey": "vault.tplBtBaaTitle",
            "summary": "HIPAA Cover Page incorporating the separately published Bonterms BAA v1.0 Standard Terms by reference.",
            "summaryKey": "vault.tplBtBaaSummary",
            "category": "privacy",
            "version": "1.0",
            "commit": "f4a14e40216c2e5752a2061af9ab53ae5e48ae8f",
            "sourceUrl": "https://github.com/Bonterms/Business-Associate-Agreement/tree/f4a14e40216c2e5752a2061af9ab53ae5e48ae8f",
            "downloadUrl": "https://raw.githubusercontent.com/Bonterms/Business-Associate-Agreement/f4a14e40216c2e5752a2061af9ab53ae5e48ae8f/Example-Cover-Page-Bonterms-BAA-2024-10-30.docx",
        },
    ]

    for spec in bonterms_specs:
        print(f"Fetching Bonterms ({spec['commit'][:8]}): {spec['title']}...")
        raw_bytes = fetch_bytes(spec["downloadUrl"])
        extract_docx_text(raw_bytes)
        meta = write_file_bytes(spec["path"], raw_bytes)
        templates.append({
            "id": spec["id"],
            "path": spec["path"],
            "filename": pathlib.Path(spec["path"]).name,
            "title": spec["title"],
            "titleKey": spec["titleKey"],
            "summary": spec["summary"],
            "summaryKey": spec["summaryKey"],
            "publisherId": "bonterms",
            "publisher": "Bonterms",
            "authority": "Bonterms",
            "authorityKey": "",
            "jurisdiction": "intl",
            "language": "en",
            "category": spec["category"],
            "format": "docx",
            "version": spec["version"],
            "license": "CC-BY-4.0",
            "licenseLabelKey": "vault.starterLicCcBy4",
            "licenseUrl": "https://creativecommons.org/licenses/by/4.0/",
            "sourceUrl": spec["sourceUrl"],
            "upstreamCommit": spec["commit"],
            "size": meta["size"],
            "sha256": meta["sha256"],
        })

    # 3. General Legal (CC0-1.0, byte-identical official originals directly from github.com/General-Legal/legal-templates)
    gl_commit = "bac15c1ec456f813e806907bcbcb1d469ddab256"
    general_legal_specs = [
        {
            "id": "intl/general-legal/mutual-nda",
            "path": "intl/general-legal/General Legal - Mutual Non-Disclosure Agreement (NDA).docx",
            "title": "Mutual Non-Disclosure Agreement (NDA)",
            "titleKey": "vault.tplGlMutualNdaTitle",
            "summary": "Standalone mutual NDA template dedicated to the public domain (CC0 1.0).",
            "summaryKey": "vault.tplGlMutualNdaSummary",
            "category": "nda",
            "upstreamFile": "docx-originals/mutual-non-disclosure-agreement-nda.docx",
            "sourceUrl": f"https://github.com/General-Legal/legal-templates/blob/{gl_commit}/docx-originals/mutual-non-disclosure-agreement-nda.docx",
        },
        {
            "id": "intl/general-legal/one-way-nda",
            "path": "intl/general-legal/General Legal - One-Way Non-Disclosure Agreement (NDA).docx",
            "title": "One-Way Non-Disclosure Agreement (NDA)",
            "titleKey": "vault.tplGlOneWayNdaTitle",
            "summary": "Standalone unilateral NDA protecting one disclosing party's confidential information (CC0 1.0).",
            "summaryKey": "vault.tplGlOneWayNdaSummary",
            "category": "nda",
            "upstreamFile": "docx-originals/one-way-non-disclosure-agreement-nda.docx",
            "sourceUrl": f"https://github.com/General-Legal/legal-templates/blob/{gl_commit}/docx-originals/one-way-non-disclosure-agreement-nda.docx",
        },
        {
            "id": "intl/general-legal/msa",
            "path": "intl/general-legal/General Legal - Master Services Agreement (MSA).docx",
            "title": "Master Services Agreement (MSA)",
            "titleKey": "vault.tplGlMsaTitle",
            "summary": "General-purpose B2B Master Services Agreement designed to pair with statements of work (CC0 1.0).",
            "summaryKey": "vault.tplGlMsaSummary",
            "category": "services",
            "upstreamFile": "docx-originals/master-services-agreement-msa.docx",
            "sourceUrl": f"https://github.com/General-Legal/legal-templates/blob/{gl_commit}/docx-originals/master-services-agreement-msa.docx",
        },
        {
            "id": "intl/general-legal/employee-offer-letter-ca-exempt",
            "path": "intl/general-legal/General Legal - Employee Offer Letter (California Exempt Employees Only).docx",
            "title": "Employee Offer Letter (California Exempt Employees Only)",
            "titleKey": "vault.tplGlOfferLetterCaTitle",
            "summary": "US California exempt-employee offer letter only; contains California at-will and exempt employment terms (CC0 1.0).",
            "summaryKey": "vault.tplGlOfferLetterCaSummary",
            "category": "employment",
            "upstreamFile": "docx-originals/employee-offer-letter.docx",
            "sourceUrl": f"https://github.com/General-Legal/legal-templates/blob/{gl_commit}/docx-originals/employee-offer-letter.docx",
        },
        {
            "id": "intl/general-legal/advisor-agreement",
            "path": "intl/general-legal/General Legal - Advisor Agreement.docx",
            "title": "Advisor Agreement",
            "titleKey": "vault.tplGlAdvisorTitle",
            "summary": "Startup and corporate advisor engagement terms covering services, IP, and confidentiality (CC0 1.0).",
            "summaryKey": "vault.tplGlAdvisorSummary",
            "category": "services",
            "upstreamFile": "docx-originals/advisor-agreement.docx",
            "sourceUrl": f"https://github.com/General-Legal/legal-templates/blob/{gl_commit}/docx-originals/advisor-agreement.docx",
        },
    ]

    for spec in general_legal_specs:
        print(f"Fetching General Legal ({gl_commit[:8]}): {spec['title']}...")
        dl_url = f"https://raw.githubusercontent.com/General-Legal/legal-templates/{gl_commit}/{spec['upstreamFile']}"
        raw_bytes = fetch_bytes(dl_url)
        extract_docx_text(raw_bytes)
        meta = write_file_bytes(spec["path"], raw_bytes)
        templates.append({
            "id": spec["id"],
            "path": spec["path"],
            "filename": pathlib.Path(spec["path"]).name,
            "title": spec["title"],
            "titleKey": spec["titleKey"],
            "summary": spec["summary"],
            "summaryKey": spec["summaryKey"],
            "publisherId": "general-legal",
            "publisher": "General Legal",
            "authority": "General Legal",
            "authorityKey": "",
            "jurisdiction": "intl",
            "language": "en",
            "category": spec["category"],
            "format": "docx",
            "version": gl_commit[:8],
            "license": "CC0-1.0",
            "licenseLabelKey": "vault.starterLicCc0",
            "licenseUrl": "https://creativecommons.org/publicdomain/zero/1.0/",
            "sourceUrl": spec["sourceUrl"],
            "upstreamCommit": gl_commit,
            "size": meta["size"],
            "sha256": meta["sha256"],
        })

    # 4. PRC Official Model Contracts (unmodified official .docx directly from SAMR htsfwb.samr.gov.cn)
    samr_specs = [
        {
            "id": "cn/prc-samr/urban-housing-lease-gf-2025-2614",
            "path": "cn/prc-samr/城镇房屋租赁合同（GF—2025—2614）.docx",
            "title": "Urban Housing Lease Contract (SAMR GF-2025-2614)",
            "titleKey": "vault.tplCnLeaseTitle",
            "summary": "Official SAMR 2025 national model urban housing lease contract (GF-2025-2614) with official instructions and warnings.",
            "summaryKey": "vault.tplCnLeaseSummary",
            "category": "lease",
            "version": "GF-2025-2614",
            "samrId": "2340996b-882d-47a4-b74d-c30784628737",
            "authority": "国家市场监督管理总局（GF—2025—2614）",
            "authorityKey": "vault.starterAuthSamr2025",
        },
        {
            "id": "cn/prc-samr/mandate-contract-gf-2025-1001",
            "path": "cn/prc-samr/委托合同（GF—2025—1001）.docx",
            "title": "Mandate / Agency Contract (SAMR GF-2025-1001)",
            "titleKey": "vault.tplCnMandateTitle",
            "summary": "Official SAMR 2025 national model mandate contract (GF-2025-1001) with full statutory guidance.",
            "summaryKey": "vault.tplCnMandateSummary",
            "category": "services",
            "version": "GF-2025-1001",
            "samrId": "50b57729-0fca-45d2-92c3-fe7e6a989815",
            "authority": "国家市场监督管理总局（GF—2025—1001）",
            "authorityKey": "vault.starterAuthSamr2025",
        },
        {
            "id": "cn/prc-samr/data-processing-gf-2025-2616",
            "path": "cn/prc-samr/数据委托处理服务合同（GF—2025—2616）.docx",
            "title": "Data Commissioned Processing Service Contract (NDA & SAMR GF-2025-2616)",
            "titleKey": "vault.tplCnDataProcTitle",
            "summary": "Official 2025 national model contract jointly issued by the National Data Administration and SAMR (GF-2025-2616).",
            "summaryKey": "vault.tplCnDataProcSummary",
            "category": "privacy",
            "version": "GF-2025-2616",
            "samrId": "6cdbe704-5a82-4dfe-822f-8cbb60528321",
            "authority": "国家数据局、国家市场监督管理总局（GF—2025—2616）",
            "authorityKey": "vault.starterAuthNdaSamr2025",
        },
        {
            "id": "cn/prc-samr/data-fusion-dev-gf-2025-2617",
            "path": "cn/prc-samr/数据融合开发合同（GF—2025—2617）.docx",
            "title": "Data Fusion & Development Contract (NDA & SAMR GF-2025-2617)",
            "titleKey": "vault.tplCnDataDevTitle",
            "summary": "Official 2025 national model contract jointly issued by the National Data Administration and SAMR (GF-2025-2617).",
            "summaryKey": "vault.tplCnDataDevSummary",
            "category": "technology",
            "version": "GF-2025-2617",
            "samrId": "13a212b8-d0ca-467c-a793-9be21ffb08c3",
            "authority": "国家数据局、国家市场监督管理总局（GF—2025—2617）",
            "authorityKey": "vault.starterAuthNdaSamr2025",
        },
        {
            "id": "cn/prc-samr/data-provision-gf-2025-2615",
            "path": "cn/prc-samr/数据提供合同（GF—2025—2615）.docx",
            "title": "Data Provision Contract (NDA & SAMR GF-2025-2615)",
            "titleKey": "vault.tplCnDataSupplyTitle",
            "summary": "Official 2025 national model contract jointly issued by the National Data Administration and SAMR (GF-2025-2615).",
            "summaryKey": "vault.tplCnDataSupplySummary",
            "category": "technology",
            "version": "GF-2025-2615",
            "samrId": "0912bdd8-c6f0-4c4b-bff1-cb9eb5762f2c",
            "authority": "国家数据局、国家市场监督管理总局（GF—2025—2615）",
            "authorityKey": "vault.starterAuthNdaSamr2025",
        },
        {
            "id": "cn/prc-samr/industrial-sales-gf-2000-0101",
            "path": "cn/prc-samr/工业品买卖合同（GF—2000—0101）.docx",
            "title": "Industrial Goods Sale Contract (SAIC/SAMR GF-2000-0101)",
            "titleKey": "vault.tplCnSalesTitle",
            "summary": "Official national model industrial goods sales contract (GF-2000-0101) from the SAMR National Model Contract Library.",
            "summaryKey": "vault.tplCnSalesSummary",
            "category": "sales",
            "version": "GF-2000-0101",
            "samrId": "f10475f4-cc79-445a-9eb6-7243f416322d",
            "authority": "国家市场监督管理总局全国合同示范文本库（GF—2000—0101）",
            "authorityKey": "vault.starterAuthSamrLib",
        },
    ]

    for spec in samr_specs:
        print(f"Fetching official SAMR model ({spec['version']}): {spec['path']}...")
        dl_url = f"https://htsfwb.samr.gov.cn/api/File/DownTemplate?id={spec['samrId']}&type=1"
        view_url = f"https://htsfwb.samr.gov.cn/View?id={spec['samrId']}"
        raw_bytes = fetch_bytes(dl_url)
        # Validate valid DOCX and zero external relationships
        with zipfile.ZipFile(io.BytesIO(raw_bytes)) as zf:
            assert "word/document.xml" in zf.namelist(), f"invalid SAMR docx: {spec['version']}"
            for n in zf.namelist():
                if n.endswith(".rels"):
                    rxml = zf.read(n).decode("utf-8", "ignore")
                    assert 'TargetMode="External"' not in rxml, f"unexpected external rel in {spec['version']}"
        meta = write_file_bytes(spec["path"], raw_bytes)
        templates.append({
            "id": spec["id"],
            "path": spec["path"],
            "filename": pathlib.Path(spec["path"]).name,
            "title": spec["title"],
            "titleKey": spec["titleKey"],
            "summary": spec["summary"],
            "summaryKey": spec["summaryKey"],
            "publisherId": "prc-samr",
            "publisher": "SAMR National Model Contract Library",
            "authority": spec["authority"],
            "authorityKey": spec["authorityKey"],
            "jurisdiction": "cn",
            "language": "zh",
            "category": spec["category"],
            "format": "docx",
            "version": spec["version"],
            "license": "LicenseRef-PRC-Official-Model",
            "licenseLabelKey": "vault.starterLicPrcOfficial",
            "licenseUrl": view_url,
            "sourceUrl": view_url,
            "upstreamCommit": spec["samrId"],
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
        "# Team Vault Starter Contract Templates — Third-Party Licenses & Provenance Notices",
        "",
        "These starter contract templates are bundled for offline import into the user's local Team Vault.",
        "Each template remains subject to its publisher's license or official publication terms below, separate from AI WorkDeck's software license (AGPL-3.0-or-later).",
        "These files are starter templates for reference only and do not constitute legal advice.",
        "",
        "## Publishers & Reuse Basis",
        "",
        "### Common Paper (CC-BY-4.0)",
        "- Source: https://commonpaper.com/standards/ (pinned GitHub commit SHAs below)",
        "- License: CC BY 4.0 (https://creativecommons.org/licenses/by/4.0/)",
        "- Notice: Formatted as .docx from official Common Paper GitHub Markdown standard terms at the pinned commits below, preserving verbatim legal provisions and explicit hierarchical clause numbering. Mutual NDA uses matched v1.0 Cover Page and v1.0 Standard Terms.",
        "",
        "### Bonterms (CC-BY-4.0)",
        "- Source: https://github.com/Bonterms (pinned GitHub commit SHAs below)",
        "- License: CC BY 4.0 (https://creativecommons.org/licenses/by/4.0/)",
        "- Notice: Unmodified official .docx Cover/Setup Pages from github.com/Bonterms. Each Cover/Setup Page incorporates the separately published Bonterms Standard Terms by reference.",
        "",
        "### General Legal (CC0-1.0)",
        f"- Source: https://github.com/General-Legal/legal-templates (pinned commit `{gl_commit}`)",
        "- License: CC0 1.0 Universal Public Domain Dedication (https://creativecommons.org/publicdomain/zero/1.0/)",
        "- Notice: Byte-identical unmodified official .docx originals from `docx-originals/`. Note: the Employee Offer Letter is explicitly restricted to California Exempt Employees Only.",
        "",
        "### State Administration for Market Regulation (SAMR) National Model Contract Library (`LicenseRef-PRC-Official-Model`)",
        "- Source: https://htsfwb.samr.gov.cn/National (exact official View/DownTemplate IDs below)",
        "- Reuse Basis: Official PRC administrative/public model contract texts published by SAMR (and jointly with the National Data Administration for GF-2025-2615/2616/2617) for free public lookup, download, and reference under Article 5(1) of the PRC Copyright Law (《中华人民共和国著作权法》第五条第一项) and the SAMR National Model Contract Library Terms of Use (文本库使用说明).",
        "- Notice: Unmodified official .docx downloads preserving official GF identifiers, publication identity, instructions, warnings, and full clauses verbatim.",
        "",
        "## Bundled Files, Pinned Provenance & Checksums",
        "",
        "| ID | Version / GF | Publisher | License | Pinned Ref / Official ID | Size (bytes) | SHA-256 |",
        "|---|---|---|---|---|---:|---|",
    ]
    for t in templates:
        ref = t["upstreamCommit"][:12] if len(t["upstreamCommit"]) == 40 else t["upstreamCommit"]
        lines.append(
            f"| `{t['id']}` | `{t['version']}` | {t['publisher']} | `{t['license']}` | `{ref}` | {t['size']} | `{t['sha256']}` |"
        )
    lines.append("")
    (OUT_DIR / "THIRD-PARTY-NOTICES.md").write_text("\n".join(lines), encoding="utf-8")

    total_bytes = sum(t["size"] for t in templates)
    print(f"\nDone! Built {len(templates)} templates, total size = {total_bytes:,} bytes ({total_bytes / 1024:.1f} KB).")


if __name__ == "__main__":
    main()
