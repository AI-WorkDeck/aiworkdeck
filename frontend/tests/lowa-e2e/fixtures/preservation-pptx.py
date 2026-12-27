# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Put synthetic authored text in master/layout shapes, separate from editor prompts."""
import sys
import zipfile
import xml.etree.ElementTree as ET

P = "{http://schemas.openxmlformats.org/presentationml/2006/main}"
A = "{http://schemas.openxmlformats.org/drawingml/2006/main}"


def add_text(tree, number, name, text, y):
    shape = ET.fromstring(f'''<p:sp xmlns:p="{P[1:-1]}" xmlns:a="{A[1:-1]}">
      <p:nvSpPr><p:cNvPr id="{number}" name="{name}"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr>
      <p:spPr><a:xfrm><a:off x="300000" y="{y}"/><a:ext cx="6000000" cy="400000"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr>
      <p:txBody><a:bodyPr/><a:lstStyle/><a:p><a:r><a:rPr lang="zh-CN" sz="1200"/><a:t>{text}</a:t></a:r></a:p></p:txBody>
    </p:sp>''')
    tree.find(".//" + P + "spTree").append(shape)


with zipfile.ZipFile(sys.argv[1]) as source, zipfile.ZipFile(sys.argv[2], "w", zipfile.ZIP_DEFLATED) as target:
    for entry in source.infolist():
        data = source.read(entry.filename)
        if entry.filename in ("ppt/slideMasters/slideMaster1.xml", "ppt/slideLayouts/slideLayout1.xml"):
            label = "master" if "slideMasters" in entry.filename else "layout"
            tree = ET.fromstring(data)
            add_text(tree, 901, label + "-firm", "合成律所 " + label + " firm", 100000)
            add_text(tree, 902, label + "-footer", "自定义页脚 " + label + " footer", 6400000)
            # A user-edited title-placeholder prompt, not a built-in editor string.
            for shape in tree.iter(P + "sp"):
                ph = shape.find(".//" + P + "ph")
                if ph is not None and ph.get("type") in ("title", "ctrTitle"):
                    text = next(shape.iter(A + "t"), None)
                    if text is not None:
                        text.text = "自定义提示 " + label + " prompt"
                        break
            data = ET.tostring(tree, encoding="utf-8", xml_declaration=True)
        target.writestr(entry.filename, data)
