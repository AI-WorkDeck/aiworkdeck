# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""python3 -I check-rule-overlap.py rules.xml...   Run on every lifecycle file before it is written to a bucket.

OSS counts "clean expired delete markers" as an Expiration, so next to rules that expire by days it takes the file
only with x-oss-allow-same-action-overlap: true. With that header OSS also takes overlaps that are mistakes. This
allows the delete-marker rule and nothing else. Exit code 1: do not write the file.
"""
import itertools
import sys
import xml.etree.ElementTree as ET

ACTIONS = ("Expiration", "NoncurrentVersionExpiration", "AbortMultipartUpload", "Transition",
           "NoncurrentVersionTransition")


def wrong_overlaps(xml):
    root = ET.fromstring(xml)
    for e in root.iter():
        e.tag = e.tag.split("}")[-1]  # what OSS returns has a default namespace
    rules = list(root.iter("Rule"))
    if not rules:
        return ["文件里没有规则"]
    found = []
    for a, b in itertools.combinations(rules, 2):
        p, q = a.findtext("Prefix") or "", b.findtext("Prefix") or ""
        if not (p.startswith(q) or q.startswith(p)):
            continue
        for action in ACTIONS:
            if a.find(action) is None or b.find(action) is None:
                continue
            markers = [r.findtext("Expiration/ExpiredObjectDeleteMarker") == "true" for r in (a, b)]
            if action == "Expiration" and markers.count(True) == 1:
                continue
            found.append("%s 重叠：%s（%s）和 %s（%s）" % (
                action, a.findtext("ID") or "?", p or "整桶", b.findtext("ID") or "?", q or "整桶"))
    return found


def main(paths):
    if not paths:
        sys.exit(__doc__)
    bad = False
    for path in paths:
        with open(path, "rb") as f:
            problems = wrong_overlaps(f.read())
        print("%s：%s" % (path, "不能写\n  " + "\n  ".join(problems) if problems else "通过"))
        bad = bad or bool(problems)
    return int(bad)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
