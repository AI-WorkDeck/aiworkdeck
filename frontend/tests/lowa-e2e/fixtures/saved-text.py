# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Read text from saved OOXML, independently of the editor's read commands.

XML prefixes, run splitting, ZIP order and generated IDs are not content.
Paragraph boundaries, cell coordinates, story boundaries and revision text are.
Only synthetic test files are passed to this script.
"""
import json
import posixpath
import sys
import zipfile
import xml.etree.ElementTree as ET

W = "{http://schemas.openxmlformats.org/wordprocessingml/2006/main}"
A = "{http://schemas.openxmlformats.org/drawingml/2006/main}"
S = "{http://schemas.openxmlformats.org/spreadsheetml/2006/main}"
R = "{http://schemas.openxmlformats.org/officeDocument/2006/relationships}"
P = "{http://schemas.openxmlformats.org/presentationml/2006/main}"


def snapshot(filename):
    result = {"parts": {}, "revisions": []}
    with zipfile.ZipFile(filename) as archive:
        roots = {n: ET.fromstring(archive.read(n)) for n in archive.namelist()
                 if n.endswith(".xml")}
        # Header/footer filenames are generated. Compare the logical section/story.
        story_names = {}
        if "word/document.xml" in roots:
            rels = ET.fromstring(archive.read("word/_rels/document.xml.rels"))
            targets = {r.get("Id"): posixpath.normpath(posixpath.join("word", r.get("Target"))).lstrip("/") for r in rels}
            for index, section in enumerate(roots["word/document.xml"].iter(W + "sectPr")):
                for kind in ("header", "footer"):
                    for ref in section.findall(W + kind + "Reference"):
                        story_names.setdefault(targets[ref.get(R + "id")], []).append(
                            f"word/{kind}/{index}/{ref.get(W + 'type')}")
        shared = []
        if "xl/sharedStrings.xml" in roots:
            shared = ["".join(t.text or "" for t in si.iter(S + "t"))
                      for si in roots["xl/sharedStrings.xml"].findall(S + "si")]
        for name, root in sorted(roots.items()):
            paragraphs = []
            if name.startswith("word/"):
                def final_text(node):
                    if node.tag in (W + "del", W + "moveFrom"):
                        return ""
                    if node.tag == W + "t":
                        return node.text or ""
                    if node.tag == W + "tab":
                        return "\t"
                    if node.tag in (W + "br", W + "cr"):
                        return "\n"
                    return "".join(final_text(child) for child in node)
                paragraphs = [final_text(p) for p in root.iter(W + "p")]
                for node in root.iter():
                    if node.tag in (W + "ins", W + "del", W + "moveFrom", W + "moveTo"):
                        text = "".join(t.text or "" for t in node.iter()
                                       if t.tag in (W + "t", W + "delText"))
                        if text:
                            result["revisions"].append([name, node.tag.split("}")[-1],
                                                       node.get(W + "author"), node.get(W + "date"), text])
            elif name.startswith("ppt/"):
                # Only the blank-template date/footer/page-number placeholders
                # have evaluated UI defaults. A plain text box containing '1'
                # or whitespace is still compared exactly, as are custom prompts.
                defaults = {}
                if name.startswith(("ppt/slideMasters/", "ppt/slideLayouts/")):
                    builtins = {"dt": ("<日期/时间>", {"8/1/2011", "<日期/时间>", " "}),
                                "ftr": ("<页脚>", {"Footer", "<页脚>", " "}),
                                "sldNum": ("<编号>", {"<#>", "‹#›", "<编号>", "1"})}
                    for shape in root.iter(P + "sp"):
                        ph = shape.find(".//" + P + "ph")
                        if ph is not None and ph.get("type") in builtins:
                            for paragraph in shape.iter(A + "p"):
                                defaults[paragraph] = builtins[ph.get("type")]
                for paragraph in root.iter(A + "p"):
                    text = "".join("\n" if t.tag == A + "br" else t.text or ""
                                   for t in paragraph.iter() if t.tag in (A + "t", A + "br"))
                    if paragraph in defaults and text in defaults[paragraph][1]:
                        text = defaults[paragraph][0]
                    paragraphs.append(text)
                paragraphs += [p.text or "" for p in root.iter(P + "text")]
            elif name.startswith("xl/") and name != "xl/sharedStrings.xml":
                sheets = [sheet.get("name") for sheet in root.iter(S + "sheet")]
                if sheets:
                    result["parts"][name + "#sheets"] = sheets
                cells = {}
                for cell in root.iter(S + "c"):
                    value = cell.findtext(S + "v", "")
                    if cell.get("t") == "s":
                        value = shared[int(value)]
                    elif cell.get("t") == "inlineStr":
                        value = "".join(t.text or "" for t in cell.iter(S + "t"))
                    formula_node = cell.find(S + "f")
                    formula = None if formula_node is None else [formula_node.text or "", sorted(formula_node.attrib.items())]
                    if value or formula is not None:
                        cells[cell.get("r")] = [value, formula]
                if cells:
                    result["parts"][name] = cells
                # Comments, header/footer stories and drawing text never replace cells.
                paragraphs = ["".join(t.text or "" for t in p.iter(S + "t"))
                              for p in root.iter(S + "text")]
                paragraphs += [p.text or "" for p in root.iter()
                               if p.tag in {S + n for n in ("oddHeader", "evenHeader", "firstHeader",
                                                            "oddFooter", "evenFooter", "firstFooter")}]
                paragraphs += ["".join(t.text or "" for t in p.iter(A + "t"))
                               for p in root.iter(A + "p")]
                name += "#text"
            text = paragraphs if name.startswith("word/") else [p for p in paragraphs if p]
            if text:
                for key in story_names.get(name, [name]):
                    result["parts"][key] = text
    return result


if __name__ == "__main__":
    print(json.dumps(snapshot(sys.argv[1]), ensure_ascii=False, sort_keys=True))
