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


class Overlap(unittest.TestCase):
    def test_only_the_marker_rule_may_overlap(self):
        self.assertEqual(C.wrong_overlaps(xml(*GOOD)), [])

    def test_mistakes(self):
        for extra in (("", DAYS % 21), ("inc/blobs/", DAYS % 5), ("inc", DAYS % 21), ("inc/", OLD), ("full/", PARTS),
                      ("inc/", MARKERS)):
            for ns in ("", ' xmlns="http://doc.oss-cn-hangzhou.aliyuncs.com"'):
                self.assertTrue(C.wrong_overlaps(xml(*(GOOD + [extra]), ns=ns)), extra)

    def test_no_rules_is_not_a_pass(self):
        self.assertTrue(C.wrong_overlaps(xml()))

    def test_exit_code(self):
        with tempfile.TemporaryDirectory() as d:
            for name, rules, code in (("good", GOOD, 0), ("bad", GOOD + [("", DAYS % 21)], 1)):
                path = os.path.join(d, name + ".xml")
                with open(path, "w") as f:
                    f.write(xml(*rules))
                run = subprocess.run([sys.executable, "-I", SCRIPT, path], stdout=subprocess.PIPE,
                                     env=dict(os.environ, PYTHONIOENCODING="utf-8"))
                self.assertEqual(run.returncode, code)


if __name__ == "__main__":
    unittest.main()
