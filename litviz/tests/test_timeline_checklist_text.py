#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""[AWD-PATCH 10] 勾选清单上给用户看的文字（dev-board#2157）。

部分清单的「首：」「末：」不许是空行；第五轮重点清单里同一句拆出的几项要各显示自己那件事，
不许一模一样、不许在半句处截断。

    python3 -I litviz/tests/test_timeline_checklist_text.py
"""
import os
import sys
import unittest

_HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(os.path.dirname(_HERE), "skills", "mqc-timeline-master", "scripts"))
import pipeline  # noqa: E402

S = ["本案系买卖合同纠纷。",
     "2022年11月3日双方签订合同，11月10日原告付款50万元，11月20日被告交货；",
     "2023年1月5日原告起诉。"]


class ChecklistTextTest(unittest.TestCase):
    def test_missing_first_last_filled_from_original_sentences(self):
        parts = [{"id": 1, "name": "签约与履行", "sids": [1, 0]},
                 {"id": 2, "name": "诉讼", "sids": [2], "first": "2023年1月5日原告起诉", "last": ""}]
        pipeline._fill_first_last(parts, S, scope={0, 1, 2})
        self.assertEqual(parts[0]["first"], S[0])
        self.assertEqual(parts[0]["last"], S[1])
        self.assertEqual(parts[1]["first"], "2023年1月5日原告起诉", "模型写了的照旧")
        self.assertEqual(parts[1]["last"], S[2])

    def test_events_from_one_sentence_show_their_own_clause(self):
        sk = [{"id": 2, "src_sids": [1], "raw": "2022年11月3日"},
              {"id": 3, "src_sids": [1], "raw": "11月10日"},
              {"id": 4, "src_sids": [1], "raw": "11月20日"}]
        got = [pipeline._event_text(e, S) for e in sk]
        self.assertEqual(len(set(got)), 3, got)
        self.assertEqual(got, ["双方签订合同", "原告付款50万元", "被告交货"])
        self.assertTrue(all(not g.endswith("…") for g in got), got)

    def test_without_raw_strips_leading_date_and_ends_at_clause(self):
        self.assertEqual(pipeline._event_text({"id": 5, "src_sids": [2]}, S), "原告起诉")


if __name__ == "__main__":
    unittest.main()
