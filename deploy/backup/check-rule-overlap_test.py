# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""python3 -I deploy/backup/check-rule-overlap_test.py"""
import importlib.util
import os
import subprocess
import sys
import tempfile
import unittest

sys.dont_write_bytecode = True
SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "check-rule-overlap.py")
spec = importlib.util.spec_from_file_location("check_rule_overlap", SCRIPT)
C = importlib.util.module_from_spec(spec)
spec.loader.exec_module(C)

DAYS = "<Expiration><Days>%d</Days></Expiration>"
OLD = "<NoncurrentVersionExpiration><NoncurrentDays>4</NoncurrentDays></NoncurrentVersionExpiration>"
PARTS = "<AbortMultipartUpload><Days>7</Days></AbortMultipartUpload>"
MARKERS = "<Expiration><ExpiredObjectDeleteMarker>true</ExpiredObjectDeleteMarker></Expiration>"


def xml(*rules, ns=""):
    body = "".join("<Rule><ID>r%d</ID><Prefix>%s</Prefix><Status>Enabled</Status>%s</Rule>" % (i, p, a)
                   for i, (p, a) in enumerate(rules))
    return "<LifecycleConfiguration%s>%s</LifecycleConfiguration>" % (ns, body)


GOOD = [("full/", DAYS % 21 + OLD), ("inc/", DAYS % 20 + OLD), ("runtimes/", OLD), ("", MARKERS + PARTS)]


NS = ("", ' xmlns="http://doc.oss-cn-hangzhou.aliyuncs.com"')


class Overlap(unittest.TestCase):
    def test_only_the_marker_rule_may_overlap(self):
        for ns in NS:
            self.assertEqual(C.problems_in(xml(*GOOD, ns=ns)), [])
        self.assertEqual(C.problems_in(xml(*GOOD, ns=' xmlns:o="http://x"').replace("</", "</o:").replace("<", "<o:")
                                       .replace("<o:/o:", "</o:")), [])

    def test_overlaps(self):
        for extra in (("", DAYS % 21), ("inc/blobs/", DAYS % 5), ("inc", DAYS % 21), ("inc/", OLD), ("full/", PARTS),
                      ("inc/", MARKERS)):
            for ns in NS:
                found = C.problems_in(xml(*(GOOD + [extra]), ns=ns))
                self.assertTrue(found and all("重叠" in x for x in found), (extra, found))

    def test_only_known_forms_pass(self):
        both = "<Expiration><Days>1</Days><ExpiredObjectDeleteMarker>true</ExpiredObjectDeleteMarker></Expiration>"
        date = "<Expiration><%s>2027-01-01T00:00:00.000Z</%s></Expiration>"
        # Each stands alone under a prefix that nothing else covers, so only the form itself can be the reason.
        for actions, why in (
                (both, "只能写一项"), (both.replace("Days", "CreatedBeforeDate"), "只能写一项"),
                (MARKERS + DAYS % 1, "两个 Expiration"), (DAYS % 1 + MARKERS, "两个 Expiration"),
                (OLD + OLD, "两个 Noncurrent"), ("<Prefix>inc/</Prefix>" + OLD, "两个 Prefix"),
                (date % ("Date", "Date"), "只能写一项"), (date % ("CreatedBeforeDate", "CreatedBeforeDate"), "只能写一项"),
                ("<Tag><Key>a</Key><Value>b</Value></Tag>" + OLD, "不认识的写法 Tag"),
                ("<Filter><Prefix>inc/</Prefix></Filter>" + OLD, "不认识的写法 Filter"),
                ("<Filter><Not><Prefix>inc/</Prefix></Not></Filter>" + OLD, "不认识的写法 Filter"),
                ("<Not><Prefix>inc/</Prefix></Not>" + OLD, "不认识的写法 Not"),
                ("<Expiraton><Days>1</Days></Expiraton>", "不认识的写法 Expiraton"),
                ("<Transition><Days>1</Days><StorageClass>IA</StorageClass></Transition>", "不认识的写法 Transition"),
                (DAYS % 0, "值不对"), (MARKERS.replace("true", "false"), "值不对"), ("<Expiration/>", "只能写一项"),
                ("", "没有动作")):
            for ns in NS:
                found = C.problems_in(xml(("alone/", actions), ns=ns))
                self.assertTrue(len(found) == 1 and why in found[0], (actions, found))
        one = xml(("alone/", OLD))
        for old, new in (("<Prefix>alone/</Prefix>", ""), ("alone/<", " alone/<"), ("Enabled", "Disabled"),
                         ("<Status>Enabled</Status>", "")):
            self.assertIn("要有一个 Prefix", C.problems_in(one.replace(old, new))[0])

    def test_not_a_rules_file(self):
        self.assertIn("只能有 Rule", C.problems_in(xml())[0])
        self.assertIn("只能有 Rule", C.problems_in(xml(*GOOD).replace("LifecycleConfiguration", "Other"))[0])
        self.assertIn("只能有 Rule", C.problems_in(xml(*GOOD).replace("</Life", "<Rules/></Life"))[0])
        self.assertIn("不是完整的 XML", C.problems_in(xml(*GOOD)[:-5])[0])

    def test_exit_code(self):
        with tempfile.TemporaryDirectory() as d:
            for name, rules, code in (("good", GOOD, 0), ("bad", GOOD + [("", DAYS % 21)], 1)):
                path = os.path.join(d, name + ".xml")
                with open(path, "w") as f:
                    f.write(xml(*rules))
                run = subprocess.run([sys.executable, "-I", SCRIPT, path], stdout=subprocess.PIPE,
                                     env=dict(os.environ, LC_ALL="C"))
                self.assertEqual(run.returncode, code)
                self.assertIn("不能写" if code else "通过", run.stdout.decode("utf-8"))


if __name__ == "__main__":
    unittest.main()
