# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""python3 -I check-rule-overlap.py rules.xml...   Run on every lifecycle file before it is written to a bucket.

OSS counts "clean expired delete markers" as an Expiration, so next to rules that expire by days it takes the file
only with x-oss-allow-same-action-overlap: true. With that header OSS also takes overlaps that are mistakes. This
allows the delete-marker rule and nothing else. It knows only the few forms our rule files use; anything else, even if
OSS would accept it, is refused, because an overlap hidden in it would go unseen. Exit code 1: do not write the file.
"""
import io
import itertools
import re
import sys
import xml.etree.ElementTree as ET

MARKER = "ExpiredObjectDeleteMarker"
ACTIONS = {"Expiration": ("Days", MARKER), "NoncurrentVersionExpiration": ("NoncurrentDays",),
           "AbortMultipartUpload": ("Days",)}


def read_rule(rule):
    """{tag: text}, and for an action {tag: name of the one thing in it}. ValueError on anything not known."""
    got = {}
    for e in rule:
        if e.tag in got:
            raise ValueError("写了两个 %s" % e.tag)
        if e.tag in ("ID", "Prefix", "Status") and not len(e):
            got[e.tag] = e.text or ""
        elif e.tag in ACTIONS:
            if len(e) != 1 or e[0].tag not in ACTIONS[e.tag] or len(e[0]):
                raise ValueError("%s 里只能写一项：%s" % (e.tag, " 或 ".join(ACTIONS[e.tag])))
            if not re.fullmatch("true" if e[0].tag == MARKER else "[1-9][0-9]*", e[0].text or ""):
                raise ValueError("%s 的值不对" % e[0].tag)
            got[e.tag] = e[0].tag
        else:
            raise ValueError("不认识的写法 %s" % e.tag)
    if got.get("Status") != "Enabled" or got.get("Prefix", " ") != got.get("Prefix", "").strip():
        raise ValueError("要有一个 Prefix（前后不带空格）和 Status Enabled")
    if not set(got) & set(ACTIONS):
        raise ValueError("没有动作")
    return got


def problems_in(xml):
    try:
        root = ET.fromstring(xml)
    except ET.ParseError as e:
        return ["不是完整的 XML：%s" % e]
    for e in root.iter():
        e.tag = e.tag.split("}")[-1]  # what OSS returns has a default namespace
    if root.tag != "LifecycleConfiguration" or not len(root) or any(e.tag != "Rule" for e in root):
        return ["LifecycleConfiguration 里要有规则，且只能有 Rule"]
    rules, found = [], []
    for n, e in enumerate(root, 1):
        try:
            rules.append(read_rule(e))
        except ValueError as err:
            found.append("第 %d 条规则（%s）：%s" % (n, e.findtext("ID") or "?", err))
    for a, b in itertools.combinations(rules, 2):
        p, q = a["Prefix"], b["Prefix"]
        if not (p.startswith(q) or q.startswith(p)):
            continue
        for action in ACTIONS:
            if action not in a or action not in b or [a[action], b[action]].count(MARKER) == 1:
                continue
            found.append("%s 重叠：%s（%s）和 %s（%s）" % (
                action, a.get("ID") or "?", p or "整桶", b.get("ID") or "?", q or "整桶"))
    return found


def main(paths):
    if not paths:
        sys.exit(__doc__)
    bad = False
    for path in paths:
        with open(path, "rb") as f:
            problems = problems_in(f.read())
        print("%s：%s" % (path, "不能写\n  " + "\n  ".join(problems) if problems else "通过"))
        bad = bad or bool(problems)
    return int(bad)


if __name__ == "__main__":
    sys.stdout = io.TextIOWrapper(sys.stdout.buffer, "utf-8", line_buffering=True)  # Python 3.6 with LC_ALL=C
    sys.exit(main(sys.argv[1:]))
