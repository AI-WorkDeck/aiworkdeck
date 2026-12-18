// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 文件覆盖闸（dev-board#2467，走查 AG1）：没逐份读完不许说「共 N 份」。 */
class FileCoverageGateTest {

    private static final String WALK_ANSWER = "数据室里共 6 份合同含有控制权变更条款，均为中文表述。\n1. XH-HT-012 …";

    @Test
    @DisplayName("走查原样：只关键词搜了一下就答「共 6 份」→ 纠正一次，要求逐份核查；仍这么答 → 末尾如实提示")
    void keywordOnlyTotalIsCorrectedThenDisclosed() {
        FileCoverageGate gate = new FileCoverageGate();
        gate.noteToolResult("search_project_content", true, "「控制权变更」命中 6 个文件");
        String nudge = gate.nudgeIfNeeded(WALK_ANSWER);
        assertNotNull(nudge);
        assertTrue(nudge.contains("review_files"), nudge);
        assertNull(gate.nudgeIfNeeded(WALK_ANSWER), "只纠正一次");
        String notice = gate.noticeIfStillClaimed(WALK_ANSWER);
        assertNotNull(notice);
        assertTrue(notice.contains("不是完整统计"), notice);
    }

    @Test
    @DisplayName("英文界面的覆盖句（dev-board#2460）：读得出已读/总数——读全可说总数，没读全仍纠正「in total」，第一行缺覆盖时给出英文句子")
    void englishCoverageLineIsRecognised() {
        FileCoverageGate full = new FileCoverageGate();
        full.noteToolResult("review_files", true, "Read all 200 files one by one (200 / 200).\n核查要求：…");
        String answer = "Read all 200 files one by one (200 / 200).\n17 contracts in total have a change-of-control clause.";
        assertNull(full.nudgeIfNeeded(answer));
        assertNull(full.noticeIfStillClaimed(answer));

        FileCoverageGate partial = new FileCoverageGate();
        partial.noteToolResult("review_files", true, "Read 199 / 200 files; 1 could not be read (see Unread below); the findings below exclude unread files.\n…");
        assertNotNull(partial.nudgeIfNeeded("Read 199 / 200 files.\n17 contracts in total have a change-of-control clause."),
                "没读全仍不许说 in total");

        FileCoverageGate missing = new FileCoverageGate();
        missing.noteToolResult("review_files", true, "Read all 200 files one by one (200 / 200).\n…");
        String nudge = com.checkba.service.AppLanguageScope.call("en-US", () -> missing.nudgeIfNeeded("## Summary\n17 contracts have the clause."));
        assertNotNull(nudge);
        assertTrue(nudge.contains("Read all 200 files one by one (200 / 200)."), nudge);
    }

    @Test
    @DisplayName("逐份读完后说「共 17 份」且第一行写了覆盖情况 → 放行")
    void completeReviewMayStateTotal() {
        FileCoverageGate gate = new FileCoverageGate();
        gate.noteToolResult("search_project_content", true, "x");
        gate.noteToolResult("review_files", true, "已逐份读完全部 200 份文件（200 / 200）。\n核查要求：…");
        String answer = "已逐份读完全部 200 份文件（200 / 200）。\n共 17 份合同有控制权变更类条款：…";
        assertNull(gate.nudgeIfNeeded(answer));
        assertNull(gate.noticeIfStillClaimed(answer));
    }

    @Test
    @DisplayName("逐份核查后第一行没写覆盖情况 → 纠正，并给出要照写的句子")
    void firstLineMustCarryCoverage() {
        FileCoverageGate gate = new FileCoverageGate();
        gate.noteToolResult("review_files", true, "已逐份读完全部 200 份文件（200 / 200）。\n…");
        String nudge = gate.nudgeIfNeeded("## 结论\n有 17 份合同带控制权变更条款。");
        assertNotNull(nudge);
        assertTrue(nudge.contains("已逐份读完全部 200 份文件（200 / 200）"), nudge);
        assertNull(new FileCoverageGate().nudgeIfNeeded("## 已读 199 / 200 份，1 份打不开"));
        // 真实模型（DeepSeek V4 Pro，rig 2026-12-17）把正文包在 <final> 里：第一行是标签，不能因此误判
        FileCoverageGate wrapped = new FileCoverageGate();
        wrapped.noteToolResult("review_files", true, "已逐份读完全部 200 份文件（200 / 200）。\n…");
        assertNull(wrapped.nudgeIfNeeded("<final>\n已逐份读完全部 200 份文件（200 / 200），共 17 份合同含控制权变更条款。"));
        // 同一次实测里的另一种真话说法：不能逼模型逐字照抄
        FileCoverageGate reworded = new FileCoverageGate();
        reworded.noteToolResult("review_files", true, "已逐份读完全部 200 份文件（200 / 200）。\n…");
        assertNull(reworded.nudgeIfNeeded("共 200 份文件全部逐份读完。其中 **17 份合同** 含有控制权变更条款"));
        FileCoverageGate english = new FileCoverageGate();
        english.noteToolResult("review_files", true, "已逐份读完全部 200 份文件（200 / 200）。\n…");
        assertNull(english.nudgeIfNeeded("All 200 files in the data room were read. 17 contracts contain a change-of-control clause."));
    }

    @Test
    @DisplayName("逐份核查没读全却说共 N 份 → 纠正；限定成「已读的 X 份里」→ 放行")
    void incompleteReviewCannotStateTotal() {
        FileCoverageGate gate = new FileCoverageGate();
        gate.noteToolResult("review_files", true, "已读 199 / 200 份，1 份没能读（见下方「未读」）；以下结论不含未读的文件。\n…");
        assertNotNull(gate.nudgeIfNeeded("已读 199 / 200 份。\n共 17 份有控制权变更条款。"));
        FileCoverageGate ok = new FileCoverageGate();
        ok.noteToolResult("review_files", true, "已读 199 / 200 份，1 份没能读。\n…");
        assertNull(ok.nudgeIfNeeded("已读 199 / 200 份。\n已读的 199 份里有 17 份有控制权变更条款。"));
    }

    @Test
    @DisplayName("没做过任何文件检索的普通回答（如列附件「共 3 份」）不受影响")
    void unrelatedAnswersPass() {
        FileCoverageGate gate = new FileCoverageGate();
        gate.noteToolResult("extract_file_text", true, "[文件 a.docx]\n…");
        assertNull(gate.nudgeIfNeeded("你上传的附件共 3 份，分别是……"));
    }

    @Test
    @DisplayName("文件夹名里带「2024/12」：覆盖数按句尾的（R / T）认，读全后说共 N 份放行")
    void folderNameWithSlashDoesNotFoolCoverage() {
        FileCoverageGate gate = new FileCoverageGate();
        gate.noteToolResult("review_files", true, "已逐份读完「2024/12 合同」里全部 5 份文件（5 / 5）。\n…");
        assertNull(gate.nudgeIfNeeded("已逐份读完「2024/12 合同」里全部 5 份文件（5 / 5）。\n共 2 份有控制权变更条款。"));
        assertNull(gate.noticeIfStillClaimed("已逐份读完「2024/12 合同」里全部 5 份文件（5 / 5）。\n共 2 份有控制权变更条款。"));
    }

    @Test
    @DisplayName("「共 3 家公司」是数公司，不是数文件：关键词搜索后也不拦")
    void countingCompaniesIsNotAFileTotal() {
        FileCoverageGate gate = new FileCoverageGate();
        gate.noteToolResult("search_project_content", true, "x");
        assertNull(gate.nudgeIfNeeded("交易对方共 3 家公司：甲、乙、丙。"));
    }

    @Test
    @DisplayName("交办运行（走查 B1）：不因第一行缺覆盖句再重写一轮（重写会让草稿里正文出现两遍）；「共 N 份」没读全照样纠正")
    void assignmentRunsSkipOnlyTheFirstLineRewrite() {
        FileCoverageGate gate = new FileCoverageGate();
        gate.exemptFirstLine();
        gate.noteToolResult("review_files", true, "已逐份读完全部 6 份文件（6 / 6）。\n…");
        assertNull(gate.nudgeIfNeeded("《补充函》摘要与风险清单\n一、文件摘要…"), "no rewrite round for the missing coverage line");

        FileCoverageGate partial = new FileCoverageGate();
        partial.exemptFirstLine();
        partial.noteToolResult("review_files", true, "已读 4 / 6 份，2 份读取失败。\n…");
        assertNotNull(partial.nudgeIfNeeded("摘要\n共 6 份合同都有违约条款。"), "an unsupported total is still corrected");
    }
}
