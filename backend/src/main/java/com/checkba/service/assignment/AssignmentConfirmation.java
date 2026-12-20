// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.ProjectTask;
import com.checkba.service.LangText;
import com.checkba.service.ai.AskUserQuestion;

import java.time.LocalDate;
import java.util.function.Function;

/**
 * create_assignment 的确认卡（dev-board#2509）。走现有确认闸：编排器在分发前拦下，出这张卡，
 * 律师点「确认」后按原参数执行一次（{@code DestructiveConfirmation.isApproval} 认这个标签）。
 */
public final class AssignmentConfirmation {
    private AssignmentConfirmation() {}

    public static final String TOOL = "create_assignment";
    public static final String CONFIRM_ZH = "确认";
    public static final String CONFIRM_ZH_HANT = "確認";
    public static final String CONFIRM_EN = "Confirm";
    static final String CANCEL_ZH = "取消";
    static final String CANCEL_EN = "Cancel";
    static final int MAX_INSTRUCTION_SHOWN = 120;

    /**
     * 律师在确认卡上点了「确认」、正在按原参数重放的那一次调用（dev-board#2509 P1-1）。
     * 编排器重放前放进来、分发完收回；工具只认这里的参数 JSON——没经过确认卡的调用什么也建不了，
     * 执行用的参数与卡上显示的是同一份、同一个解析器读的。
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, String> APPROVED =
            new java.util.concurrent.ConcurrentHashMap<>();

    public static void approve(String conversationId, String argsJson) {
        if (conversationId != null && argsJson != null) APPROVED.put(conversationId, argsJson);
    }

    public static void withdraw(String conversationId) {
        if (conversationId != null) APPROVED.remove(conversationId);
    }

    /** 取走这条会话刚确认的参数；没有（没过卡）返回 null。 */
    public static String takeApproved(String conversationId) {
        return conversationId == null ? null : APPROVED.remove(conversationId);
    }

    /** 单选回答里，这几个标签算「确认」。 */
    public static boolean isConfirmLabel(String label) {
        return CONFIRM_ZH.equals(label) || CONFIRM_ZH_HANT.equals(label) || CONFIRM_EN.equals(label);
    }

    /** 参数必须先过 {@link AssignmentDraft#validate()}；不合法的调用不出卡。 */
    public static AskUserQuestion question(String argsJson, String id, String capLabel) {
        return question(argsJson, id, capLabel, null);
    }

    /** 同 {@link #question(String, String, String)}；关联项目日程时可传入查找函数以在确认卡上展示准确日期与名称。 */
    public static AskUserQuestion question(String argsJson, String id, String capLabel,
                                           Function<Long, ProjectTask> taskLookup) {
        AssignmentDraft d = AssignmentDraft.fromArgsJson(argsJson).validate();
        LocalDate targetDate = d.targetDate();
        String targetLabel = d.targetLabel();
        if (AssistantAssignment.DATE_APPROACHING.equals(d.triggerType()) && d.sourceTaskId() != null && taskLookup != null) {
            ProjectTask task = taskLookup.apply(d.sourceTaskId());
            if (task != null) {
                if (task.getDueDate() != null) targetDate = task.getDueDate();
                if ((targetLabel == null || targetLabel.isBlank()) && task.getTitle() != null && !task.getTitle().isBlank()) {
                    targetLabel = task.getTitle().strip();
                }
            }
        }
        String when = AssignmentTexts.when(d.triggerType(), d.frequency(), d.dayOfWeek(), d.timeOfDay(),
                targetDate, d.leadDays(), targetLabel);
        String what = shorten(d.instruction());
        String safetyZh = d.isProposeRevision()
                ? "以待审修订建议呈现，经你接受前不改原文件。"
                : "结果存成新文件，不改原文件。";
        String safetyEn = d.isProposeRevision()
                ? "Proposed as pending tracked changes; your files are not changed until you accept."
                : "Results are saved as new files; your files are not changed.";
        // 三行短句，统一标点并以不换行空格紧锁金额，避免在 $5.00 前孤立断行（dev-board#2509 Round-4 Bug #8）
        String q = LangText.of(
                when + "：" + what + "。\n" + safetyZh + "\n每月上限\u00A0" + capLabel + "，可在交办里修改。",
                "Standing instruction (" + lowerFirst(when) + "): " + what + ".\n"
                        + safetyEn + "\n"
                        + "Monthly cap\u00A0" + capLabel + ", editable in Standing Instructions.");
        JSONArray options = new JSONArray();
        options.add(new JSONObject().set("label", LangText.of(CONFIRM_ZH, CONFIRM_EN)).set("description", ""));
        options.add(new JSONObject().set("label", LangText.of(CANCEL_ZH, CANCEL_EN)).set("description", ""));
        // 卡片标题上限 16 字（AskUserQuestion.MAX_HEADER_CHARS），英文放不下「Standing instruction」，正文首句补上
        return AskUserQuestion.of(q, options.toString(), false, LangText.of("交办", "Instruction"), id)
                .withoutOther()
                .withConfirmKind("assignment");
    }

    /** "$5.00" / "¥30.00"。 */
    public static String capLabel(long cents, String currency) {
        String amount = String.format(java.util.Locale.ROOT, "%d.%02d", cents / 100, Math.abs(cents % 100));
        return "CNY".equals(currency) ? "¥" + amount : "$" + amount;
    }

    private static String lowerFirst(String s) {
        return s.isEmpty() ? s : Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    private static String shorten(String instruction) {
        String s = instruction.replaceAll("\\s+", " ").strip();
        s = s.replaceAll("[。．.！!；;，,、：:\\s]+$", "");
        return s.length() <= MAX_INSTRUCTION_SHOWN ? s : s.substring(0, MAX_INSTRUCTION_SHOWN) + "…";
    }
}
