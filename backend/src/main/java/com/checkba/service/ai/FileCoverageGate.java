// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.ai.tools.FileReviewTools;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 文件覆盖闸（dev-board#2467，走查 AG1）：问一批文件时，回答不能在没读全的情况下说「共 N 份」，
 * 用过逐份核查时第一行必须写覆盖情况。
 *
 * <p>两种情形各纠正一次（隐形追加一轮）：
 * <ol>
 *   <li>本轮做过 {@code review_files}，回答第一行没写「已逐份读完 / 已读 X / Y 份」；</li>
 *   <li>回答说了「共 N 份」，但本轮只做过关键词搜索（{@code search_project_content}）、没逐份读完，
 *       或逐份核查本身没读全。</li>
 * </ol>
 * 纠正后仍说「共 N 份」，在回答末尾如实告诉用户这不是完整统计。每个 RunGuard 一份，非线程共享。
 */
final class FileCoverageGate {

    /** review_files 回执的第一行就是覆盖句：「已逐份读完…（R / T）」或「已读 R / T 份…」；英文界面「Read all N files … (R / T).」或「Read R / T files…」。 */
    private static final Pattern TOOL_COVERAGE = Pattern.compile("\\A((?:已逐份读完|已读 |Read )[^\\n]+)");
    /** 覆盖数只认句尾的「（R / T）」或句首的「已读 R / T 份」：文件夹名里的「2024/12」不能当成覆盖数。 */
    private static final Pattern READ_OF_TOTAL = Pattern.compile(
            "（(\\d+) / (\\d+)）|^已读 (\\d+) / (\\d+) 份|\\((\\d+) / (\\d+)\\)\\.?$|^Read (\\d+) / (\\d+) files");
    /** 回答第一行的覆盖说法。 */
    private static final Pattern ANSWER_COVERAGE = Pattern.compile(
            "已逐份读完|逐份(?:读|看|核查)了|已读\\s*\\d+\\s*/\\s*\\d+|\\d+\\s*/\\s*\\d+\\s*份"
                    + "|read\\s+(?:all\\s+)?\\d+\\s+(?:of|/)\\s+\\d+|read\\s+all\\s+\\d+\\s+files|\\d+\\s+of\\s+\\d+\\s+files",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern READ_VERB = Pattern.compile("读|核查|审阅|审查|查阅|看完|\\bread\\b|review|check", Pattern.CASE_INSENSITIVE);
    /** 「共 N 份」类的总数断言。 */
    private static final Pattern TOTAL_CLAIM = Pattern.compile(
            "(?:共|一共|总共|合计)(?:有|计)?\\s*\\d+\\s*(?:份|个文件|个合同)"
                    + "|\\b(?:a\\s+total\\s+of|in\\s+total)\\s+\\d+|\\b\\d+\\s+(?:contracts|files|agreements)\\s+in\\s+total",
            Pattern.CASE_INSENSITIVE);
    /** 已把结论限定在已读范围内。 */
    private static final Pattern QUALIFIED = Pattern.compile(
            "已读的\\s*\\d+\\s*份(?:里|中)|没有逐份|未逐份|可能不全|可能找不全|不完整|only\\s+(?:a\\s+)?keyword|may\\s+be\\s+incomplete|not\\s+every\\s+file",
            Pattern.CASE_INSENSITIVE);

    private boolean keywordSearched;
    private boolean reviewRan;
    private boolean reviewComplete;
    private String reviewCoverage;
    private String reviewRead;
    private String reviewTotal;
    private boolean nudged;
    private boolean firstLineExempt;

    /** 不要求第一行写覆盖句（交办运行，dev-board#2509 走查 B1）；「共 N 份」的核对不受影响。 */
    void exemptFirstLine() {
        firstLineExempt = true;
    }

    void noteToolResult(String toolName, boolean success, String output) {
        if (!success || output == null) return;
        if ("search_project_content".equals(toolName)) {
            keywordSearched = true;
        } else if (FileReviewTools.TOOL_NAME.equals(toolName)) {
            Matcher m = TOOL_COVERAGE.matcher(output);
            if (!m.find()) return;
            reviewRan = true;
            reviewCoverage = m.group(1).trim();
            Matcher n = READ_OF_TOTAL.matcher(reviewCoverage);
            // 后一次覆盖更全的核查算数（例如先查一个文件夹，再查整个项目）
            boolean found = n.find();
            if (found) {
                for (int g = 1; g < n.groupCount(); g += 2) {
                    if (n.group(g) != null) {
                        reviewRead = n.group(g);
                        reviewTotal = n.group(g + 1);
                        break;
                    }
                }
            }
            boolean complete = found && reviewRead.equals(reviewTotal);
            reviewComplete = reviewComplete || complete;
        }
    }

    /** 第一次：返回给模型的隐形纠正（null = 放行）。 */
    String nudgeIfNeeded(String content) {
        if (nudged || content == null || content.isBlank()) return null;
        if (reviewRan && !firstLineExempt && !statesCoverage(firstLine(content))) {
            nudged = true;
            return LangText.of(
                    "[系统提醒] 你用 review_files 逐份核查过，但回答第一行没有写读了几份、共几份。重写回答：第一行照写「" + reviewCoverage
                            + "」，其余内容保持不变。",
                    "[System reminder] You ran review_files, but the first line of your answer does not say how many files were read out of how many. "
                            + "Rewrite the answer so its first line states this coverage in the answer's language: \"" + reviewCoverage + "\"; keep the rest unchanged.");
        }
        if (unsupportedTotal(content)) {
            nudged = true;
            return reviewRan
                    ? LangText.of(
                            "[系统提醒] 逐份核查没有读全（" + reviewCoverage + "），回答却写了「共 N 份」。改成「已读的 X 份里有 N 份」，并写明哪些没读。",
                            "[System reminder] The file review did not cover every file (" + reviewCoverage + "), yet the answer states a total. "
                                    + "Say \"N among the X files read\" and list what was not read.")
                    : LangText.of(
                            "[系统提醒] 你只用关键词搜索找了文件，没有逐份读完，回答却写了「共 N 份」——关键词会漏掉换了说法的条款。"
                                    + "用 review_files 逐份读完范围内的每一份（问题只涉及某个文件夹时用 folderPath 限定），再按回执的覆盖情况重写回答（第一行写读了几份、共几份）。",
                            "[System reminder] You only ran a keyword search and did not read every file, yet the answer states a total. "
                                    + "Keyword search misses clauses worded differently. Read every file in scope with review_files (pass folderPath when the question is about one folder), then rewrite the answer "
                                    + "with the coverage line first (files read out of total).");
        }
        return null;
    }

    /** 纠正过一次仍说「共 N 份」：回答末尾给用户的如实说明（null = 不需要）。 */
    String noticeIfStillClaimed(String content) {
        if (!nudged || !unsupportedTotal(content)) return null;
        return LangText.of(
                "\n\n> 提示：本轮没有逐份读完范围内的每一份文件，上文的总数只是已找到的部分，不是完整统计。需要完整结果时，请让 AI「逐份核查全部文件」。",
                "\n\n> Note: this turn did not read every file in scope, so the total above covers only what was found, not every file. "
                        + "Ask the AI to review every file if you need a complete answer.");
    }

    private boolean unsupportedTotal(String content) {
        if (content == null || reviewComplete) return false;
        if (!keywordSearched && !reviewRan) return false;
        return TOTAL_CLAIM.matcher(content).find() && !QUALIFIED.matcher(content).find();
    }

    /** 第一行说了覆盖情况：固定说法，或写出了核查的总份数 / 已读份数并带「读 / 核查」之类的动词（「共 200 份文件全部逐份读完」）。 */
    private boolean statesCoverage(String line) {
        if (ANSWER_COVERAGE.matcher(line).find()) return true;
        boolean namesCount = (reviewTotal != null && line.contains(reviewTotal)) || (reviewRead != null && line.contains(reviewRead));
        return namesCount && READ_VERB.matcher(line).find();
    }

    static String firstLine(String content) {
        for (String line : content.strip().split("\\R")) {
            // 先去掉 <final> 之类的协议标签（模型常把正文包在里面），再去掉 Markdown 记号
            String s = line.replaceAll("</?[A-Za-z_][\\w-]*(?:\\s[^>]*)?>", "").replaceAll("^[\\s#>*\\-]+", "").trim();
            if (!s.isEmpty()) return s;
        }
        return "";
    }
}
